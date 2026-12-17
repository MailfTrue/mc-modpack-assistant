package dev.modpack.bridge.telegram;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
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

/**
 * Telegram Bot API поверх java.net.http: ровно те методы, что нужны боту. Без сторонних библиотек.
 * Токен никогда не попадает в логи: ошибки описываются кодом и текстом ответа Telegram.
 */
public class TelegramApi {
	private static final Logger LOG = LoggerFactory.getLogger("modpack-bridge/telegram");
	public static final int LONG_POLL_SECONDS = 50;

	/** Ошибка Telegram: HTTP-код, описание, и retry_after при 429. */
	public static class ApiException extends IOException {
		public final int code;
		public final String description;
		public final int retryAfter;

		public ApiException(int code, String description, int retryAfter) {
			super("Telegram " + code + ": " + description);
			this.code = code;
			this.description = description;
			this.retryAfter = retryAfter;
		}

		public boolean isBadRequest() {
			return code == 400;
		}

		public boolean isRetryAfter() {
			return code == 429;
		}
	}

	/** Сетевая ошибка (не ответ Telegram). */
	public static class NetworkException extends IOException {
		public NetworkException(String message, Throwable cause) {
			super(message, cause);
		}
	}

	private final String token;
	private final HttpClient http;
	private final String base;

	public TelegramApi(String token) {
		this.token = token;
		this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
		this.base = "https://api.telegram.org/bot" + token + "/";
	}

	protected TelegramApi() {
		this.token = "";
		this.http = null;
		this.base = "";
	}

	public JsonObject getMe() throws IOException, InterruptedException {
		return call("getMe", new JsonObject(), Duration.ofSeconds(30)).getAsJsonObject();
	}

	public JsonArray getUpdates(long offset) throws IOException, InterruptedException {
		JsonObject body = new JsonObject();
		body.addProperty("offset", offset);
		body.addProperty("timeout", LONG_POLL_SECONDS);
		JsonArray allowed = new JsonArray();
		allowed.add("message");
		body.add("allowed_updates", allowed);
		return call("getUpdates", body, Duration.ofSeconds(LONG_POLL_SECONDS + 20)).getAsJsonArray();
	}

	/**
	 * Отправить сообщение. HTML по умолчанию; parseMode=null — обычный текст.
	 * Возвращает message_id.
	 */
	public JsonObject sendMessage(long chatId, String text, String parseMode, Integer replyTo, boolean silent,
			JsonObject replyMarkup) throws IOException, InterruptedException {
		JsonObject body = new JsonObject();
		body.addProperty("chat_id", chatId);
		body.addProperty("text", text);
		if (parseMode != null) {
			body.addProperty("parse_mode", parseMode);
		}
		body.addProperty("disable_notification", silent);
		JsonObject preview = new JsonObject();
		preview.addProperty("is_disabled", true);
		body.add("link_preview_options", preview);
		if (replyTo != null) {
			JsonObject reply = new JsonObject();
			reply.addProperty("message_id", replyTo);
			reply.addProperty("allow_sending_without_reply", true);
			body.add("reply_parameters", reply);
		}
		if (replyMarkup != null) {
			body.add("reply_markup", replyMarkup);
		}
		return call("sendMessage", body, Duration.ofSeconds(30)).getAsJsonObject();
	}

	public void editMessageText(long chatId, int messageId, String html, JsonObject replyMarkup)
			throws IOException, InterruptedException {
		JsonObject body = new JsonObject();
		body.addProperty("chat_id", chatId);
		body.addProperty("message_id", messageId);
		body.addProperty("text", html);
		body.addProperty("parse_mode", "HTML");
		JsonObject preview = new JsonObject();
		preview.addProperty("is_disabled", true);
		body.add("link_preview_options", preview);
		if (replyMarkup != null) {
			body.add("reply_markup", replyMarkup);
		}
		call("editMessageText", body, Duration.ofSeconds(30));
	}

	public void pinChatMessage(long chatId, int messageId) throws IOException, InterruptedException {
		JsonObject body = new JsonObject();
		body.addProperty("chat_id", chatId);
		body.addProperty("message_id", messageId);
		body.addProperty("disable_notification", true);
		call("pinChatMessage", body, Duration.ofSeconds(30));
	}

	public void sendChatAction(long chatId, String action) throws IOException, InterruptedException {
		JsonObject body = new JsonObject();
		body.addProperty("chat_id", chatId);
		body.addProperty("action", action);
		call("sendChatAction", body, Duration.ofSeconds(15));
	}

	/** Скачать файл по file_id (фото, документ). */
	public byte[] download(String fileId) throws IOException, InterruptedException {
		JsonObject body = new JsonObject();
		body.addProperty("file_id", fileId);
		JsonObject file = call("getFile", body, Duration.ofSeconds(30)).getAsJsonObject();
		String path = file.get("file_path").getAsString();
		HttpRequest request = HttpRequest.newBuilder(URI.create("https://api.telegram.org/file/bot" + token + "/" + path))
				.timeout(Duration.ofSeconds(60)).GET().build();
		HttpResponse<byte[]> response = send(request, HttpResponse.BodyHandlers.ofByteArray());
		if (response.statusCode() != 200) {
			throw new ApiException(response.statusCode(), "не удалось скачать файл", 0);
		}
		return response.body();
	}

	protected JsonElement call(String method, JsonObject body, Duration timeout) throws IOException, InterruptedException {
		HttpRequest request = HttpRequest.newBuilder(URI.create(base + method))
				.timeout(timeout)
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
				.build();
		HttpResponse<String> response = send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		JsonObject json;
		try {
			json = JsonParser.parseString(response.body()).getAsJsonObject();
		} catch (RuntimeException e) {
			throw new ApiException(response.statusCode(), "не JSON в ответе", 0);
		}
		if (json.has("ok") && json.get("ok").getAsBoolean()) {
			return json.get("result");
		}
		int code = json.has("error_code") ? json.get("error_code").getAsInt() : response.statusCode();
		String description = json.has("description") ? json.get("description").getAsString() : "ошибка";
		int retryAfter = 0;
		if (json.has("parameters") && json.getAsJsonObject("parameters").has("retry_after")) {
			retryAfter = json.getAsJsonObject("parameters").get("retry_after").getAsInt();
		}
		throw new ApiException(code, description, retryAfter);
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
		return text.replaceAll("bot\\d+:[A-Za-z0-9_-]+", "bot<token>");
	}

	static Logger log() {
		return LOG;
	}
}
