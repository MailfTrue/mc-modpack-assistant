package dev.modpack.bridge.discord;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Discord REST API (v10) поверх java.net.http: ровно те вызовы, что нужны боту. Без сторонних библиотек.
 * Токен живёт только в заголовке Authorization и никогда не попадает в логи: {@link #describe} вырезает его
 * из любого текста ошибки.
 */
public class DiscordApi {
	private static final Logger LOG = LoggerFactory.getLogger("modpack-bridge/discord");
	public static final String BASE = "https://discord.com/api/v10";
	/** Вид токена бота: три base64-части через точки. */
	private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{20,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{20,}");
	/** Откуда разрешено скачивать вложения (скриншоты к вопросам). */
	private static final Set<String> CDN_HOSTS = Set.of("cdn.discordapp.com", "media.discordapp.net");
	private static final int MAX_DOWNLOAD = 20 * 1024 * 1024;

	/** Ошибка Discord: HTTP-статус, код ошибки Discord (10008 — сообщение не найдено…), текст и retry_after при 429. */
	public static class ApiException extends IOException {
		public final int status;
		public final int code;
		public final String description;
		/** Сколько секунд ждать при 429 (0 — не лимит частоты). */
		public final double retryAfter;

		public ApiException(int status, int code, String description, double retryAfter) {
			super("Discord " + status + (code > 0 ? " (" + code + ")" : "") + ": " + description);
			this.status = status;
			this.code = code;
			this.description = description;
			this.retryAfter = retryAfter;
		}

		public boolean isRateLimited() {
			return status == 429;
		}

		public boolean isNotFound() {
			return status == 404 || code == 10008;
		}

		public boolean isForbidden() {
			return status == 403;
		}

		public boolean isUnauthorized() {
			return status == 401;
		}

		public boolean isServerError() {
			return status >= 500;
		}
	}

	/** Сетевая ошибка (не ответ Discord). */
	public static class NetworkException extends IOException {
		public NetworkException(String message, Throwable cause) {
			super(message, cause);
		}
	}

	private final String token;
	private final HttpClient http;
	/** Маршрут → момент, до которого его лимит исчерпан (X-RateLimit-Remaining: 0). */
	private final Map<String, Long> exhaustedUntil = new ConcurrentHashMap<>();

	public DiscordApi(String token) {
		this.token = token;
		this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
	}

	/** Для тестов: без сети, {@link #call} переопределяется. */
	protected DiscordApi() {
		this.token = "";
		this.http = null;
	}

	/** Бот как пользователь Discord: id, username. */
	public JsonObject me() throws IOException, InterruptedException {
		return call("GET", "/users/@me", null, Duration.ofSeconds(30)).getAsJsonObject();
	}

	/** Адрес gateway для этого бота (GET /gateway/bot). */
	public String gatewayUrl() throws IOException, InterruptedException {
		JsonObject info = call("GET", "/gateway/bot", null, Duration.ofSeconds(30)).getAsJsonObject();
		if (info.has("session_start_limit")) {
			JsonObject limit = info.getAsJsonObject("session_start_limit");
			int remaining = limit.has("remaining") ? limit.get("remaining").getAsInt() : -1;
			if (remaining >= 0 && remaining < 50) {
				LOG.warn("discord: осталось {} подключений к gateway за сутки — бот слишком часто переподключается", remaining);
			}
		}
		return info.get("url").getAsString();
	}

	/**
	 * Отправить сообщение. Упоминания (@everyone, @роль, @пользователь) в тексте никого не пингуют.
	 *
	 * @param replyTo    id сообщения, на которое отвечаем, или null
	 * @param components кнопки (см. {@link #linkButton}) или null
	 */
	public JsonObject createMessage(String channelId, String content, String replyTo, JsonArray components)
			throws IOException, InterruptedException {
		JsonObject body = new JsonObject();
		body.addProperty("content", content);
		body.add("allowed_mentions", noMentions());
		if (replyTo != null) {
			JsonObject reference = new JsonObject();
			reference.addProperty("message_id", replyTo);
			reference.addProperty("fail_if_not_exists", false);
			body.add("message_reference", reference);
		}
		if (components != null) {
			body.add("components", components);
		}
		return call("POST", "/channels/" + channelId + "/messages", body, Duration.ofSeconds(30)).getAsJsonObject();
	}

	public JsonObject editMessage(String channelId, String messageId, String content, JsonArray components)
			throws IOException, InterruptedException {
		JsonObject body = new JsonObject();
		body.addProperty("content", content);
		body.add("allowed_mentions", noMentions());
		body.add("components", components == null ? new JsonArray() : components);
		return call("PATCH", "/channels/" + channelId + "/messages/" + messageId, body, Duration.ofSeconds(30))
				.getAsJsonObject();
	}

	/** Закрепить сообщение (нужно право Manage Messages). */
	public void pinMessage(String channelId, String messageId) throws IOException, InterruptedException {
		call("PUT", "/channels/" + channelId + "/pins/" + messageId, null, Duration.ofSeconds(30));
	}

	/** Индикатор «бот печатает…» на ~10 секунд. */
	public void triggerTyping(String channelId) throws IOException, InterruptedException {
		call("POST", "/channels/" + channelId + "/typing", null, Duration.ofSeconds(15));
	}

	/** Скачать вложение с CDN Discord (картинку к вопросу). */
	public byte[] download(String url) throws IOException, InterruptedException {
		URI uri = URI.create(url);
		if (!"https".equals(uri.getScheme()) || uri.getHost() == null || !CDN_HOSTS.contains(uri.getHost().toLowerCase(Locale.ROOT))) {
			throw new ApiException(0, 0, "вложение не с CDN Discord: " + uri.getHost(), 0);
		}
		HttpRequest request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(60)).GET().build();
		HttpResponse<byte[]> response = send(request, HttpResponse.BodyHandlers.ofByteArray());
		if (response.statusCode() != 200) {
			throw new ApiException(response.statusCode(), 0, "не удалось скачать вложение", 0);
		}
		if (response.body().length > MAX_DOWNLOAD) {
			throw new ApiException(0, 0, "вложение больше 20 МБ", 0);
		}
		return response.body();
	}

	/** Кнопка-ссылка под сообщением (работает в обычных сообщениях бота, без slash-команд). */
	public static JsonArray linkButton(String label, String url) {
		JsonObject button = new JsonObject();
		button.addProperty("type", 2);
		button.addProperty("style", 5);
		button.addProperty("label", label);
		button.addProperty("url", url);
		JsonArray buttons = new JsonArray();
		buttons.add(button);
		JsonObject row = new JsonObject();
		row.addProperty("type", 1);
		row.add("components", buttons);
		JsonArray rows = new JsonArray();
		rows.add(row);
		return rows;
	}

	private static JsonObject noMentions() {
		JsonObject allowed = new JsonObject();
		allowed.add("parse", new JsonArray());
		allowed.addProperty("replied_user", false);
		return allowed;
	}

	/**
	 * Запрос к API. Ответ без тела (204) — JsonNull. При 429 — ApiException с retry_after; если Discord сообщил,
	 * что лимит маршрута исчерпан, следующий запрос по нему подождёт сам.
	 */
	protected JsonElement call(String method, String path, JsonObject body, Duration timeout)
			throws IOException, InterruptedException {
		String route = route(method, path);
		waitForRoute(route);
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(BASE + path))
				.timeout(timeout)
				.header("Authorization", "Bot " + token)
				.header("User-Agent", "DiscordBot (https://github.com/MailfTrue/mc-modpack-assistant, 1.0)");
		if (body == null) {
			builder.method(method, HttpRequest.BodyPublishers.noBody());
		} else {
			builder.header("Content-Type", "application/json")
					.method(method, HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
		}
		HttpResponse<String> response = send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		rememberLimit(route, response);
		int status = response.statusCode();
		String text = response.body() == null ? "" : response.body();
		JsonObject json = null;
		if (!text.isBlank()) {
			try {
				JsonElement parsed = JsonParser.parseString(text);
				json = parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
				if (status >= 200 && status < 300) {
					return parsed;
				}
			} catch (RuntimeException e) {
				if (status >= 200 && status < 300) {
					throw new ApiException(status, 0, "не JSON в ответе", 0);
				}
			}
		}
		if (status >= 200 && status < 300) {
			return JsonNull.INSTANCE;
		}
		int code = json != null && json.has("code") ? json.get("code").getAsInt() : 0;
		String description = json != null && json.has("message") ? json.get("message").getAsString()
				: text.isBlank() ? "ошибка" : text.substring(0, Math.min(200, text.length()));
		double retryAfter = 0;
		if (status == 429) {
			if (json != null && json.has("retry_after")) {
				retryAfter = json.get("retry_after").getAsDouble();
			} else {
				retryAfter = response.headers().firstValue("Retry-After").map(Double::parseDouble).orElse(1.0);
			}
		}
		throw new ApiException(status, code, description, retryAfter);
	}

	/** Ключ лимита: метод и путь до id канала (id сообщений и пользователей — не часть маршрута). */
	static String route(String method, String path) {
		return method + " " + path.replaceAll("(?<=/)\\d{15,}(?=/|$)", "{id}").replaceFirst("/channels/\\{id\\}",
				"/channels/" + channelOf(path));
	}

	private static String channelOf(String path) {
		int start = path.indexOf("/channels/");
		if (start < 0) {
			return "{id}";
		}
		int from = start + "/channels/".length();
		int end = path.indexOf('/', from);
		return end < 0 ? path.substring(from) : path.substring(from, end);
	}

	private void waitForRoute(String route) throws InterruptedException {
		Long until = exhaustedUntil.get(route);
		if (until != null) {
			long wait = until - System.currentTimeMillis();
			if (wait > 0) {
				Thread.sleep(Math.min(wait, 10_000));
			}
			exhaustedUntil.remove(route);
		}
	}

	private void rememberLimit(String route, HttpResponse<?> response) {
		Optional<String> remaining = response.headers().firstValue("X-RateLimit-Remaining");
		Optional<String> reset = response.headers().firstValue("X-RateLimit-Reset-After");
		if (remaining.isPresent() && reset.isPresent() && "0".equals(remaining.get())) {
			try {
				exhaustedUntil.put(route, System.currentTimeMillis() + (long) (Double.parseDouble(reset.get()) * 1000) + 50);
			} catch (NumberFormatException e) {
				// заголовок не разобрался — положимся на 429
			}
		}
	}

	private <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
			throws IOException, InterruptedException {
		try {
			return http.send(request, handler);
		} catch (IOException e) {
			throw new NetworkException(e.getClass().getSimpleName() + ": " + e.getMessage(), e);
		}
	}

	/** Описание ошибки для логов без токена. */
	public static String describe(Exception e) {
		String text = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
		return redact(text);
	}

	/** Вырезать всё похожее на токен бота. */
	public static String redact(String text) {
		return text == null ? null : TOKEN.matcher(text).replaceAll("<token>");
	}
}
