package dev.modpack.bridge.discord;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Discord Gateway по WebSocket: identify, heartbeat, resume и переподключение; наружу отдаёт только
 * MESSAGE_CREATE. Протокол (разбор payload и реакция на op-коды) отделён от транспорта ({@link Connector}),
 * чтобы проверять его тестами на записанных JSON без сети.
 *
 * <p>Все изменения состояния — под монитором объекта: события приходят из потоков WebSocket и таймера.
 */
public final class DiscordGateway {
	private static final Logger LOG = LoggerFactory.getLogger("modpack-bridge/discord");
	/** GUILDS, GUILD_MESSAGES, MESSAGE_CONTENT (последний — привилегированный, включается в Developer Portal). */
	public static final int INTENTS = (1) | (1 << 9) | (1 << 15);
	public static final int VERSION = 10;
	/** Задержка первого переподключения; дальше удваивается до минуты. Для тестов. */
	static long reconnectBaseMillis = 1000;
	/** false — heartbeat по таймеру не запускается (тесты зовут heartbeatTick сами). */
	static boolean heartbeatTimer = true;

	/** Открытое соединение: отправить текст, закрыть. */
	public interface Socket {
		void send(String text);

		void close(int code, String reason);
	}

	/** Транспорт: открыть WebSocket и доставлять gateway его события (onText/onClose/onError). */
	public interface Connector {
		Socket connect(String url, DiscordGateway gateway) throws IOException;
	}

	/** Что gateway отдаёт боту. */
	public interface Listener {
		default void onReady(String userId, String username) {
		}

		void onMessage(DiscordMessage message);
	}

	/** Откуда брать адрес gateway (GET /gateway/bot). */
	public interface UrlSource {
		String gatewayUrl() throws IOException, InterruptedException;
	}

	private final String token;
	private final UrlSource urls;
	private final Listener listener;
	private final Connector connector;
	private final ScheduledExecutorService timer;

	private volatile boolean running;
	private volatile boolean fatal;
	private Socket socket;
	/** Соединения, которые закрыли мы сами: их запоздалые onClose/onText не должны запускать ещё одно переподключение. */
	private final Set<Socket> dead = Collections.newSetFromMap(new WeakHashMap<>());
	private String sessionId;
	private String resumeUrl;
	private Integer seq;
	private boolean resume;
	private boolean acked = true;
	private int failures;
	private ScheduledFuture<?> heartbeat;

	public DiscordGateway(String token, UrlSource urls, Listener listener, Connector connector) {
		this.token = token;
		this.urls = urls;
		this.listener = listener;
		this.connector = connector;
		this.timer = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "modpack-bridge-discord-gateway");
			t.setDaemon(true);
			return t;
		});
	}

	public void start() {
		running = true;
		timer.execute(this::connect);
	}

	public void stop() {
		running = false;
		synchronized (this) {
			stopHeartbeat();
			Socket s = socket;
			socket = null;
			if (s != null) {
				dead.add(s);
				try {
					s.close(1000, "server stopped");
				} catch (RuntimeException e) {
					// соединение уже могло закрыться
				}
			}
		}
		timer.shutdownNow();
	}

	/** Кадр или закрытие не от текущего соединения — хвост старого, пропускаем. */
	private boolean stale(Socket from) {
		return dead.contains(from) || (socket != null && from != socket);
	}

	/** true — бот остановлен навсегда из-за ошибки конфигурации (неверный токен, не включены intents). */
	public boolean isFatal() {
		return fatal;
	}

	private void connect() {
		if (!running) {
			return;
		}
		String url;
		boolean resuming;
		String known;
		synchronized (this) {
			resuming = resume;
			known = resumeUrl;
		}
		try {
			String base = resuming && known != null ? known : urls.gatewayUrl();
			url = base + (base.contains("?") ? "&" : "?") + "v=" + VERSION + "&encoding=json";
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return;
		} catch (DiscordApi.ApiException e) {
			if (e.isUnauthorized()) {
				LOG.error("discord: неверный токен бота — бот остановлен");
				fatal = true;
				running = false;
				return;
			}
			LOG.warn("discord: не удалось узнать адрес gateway: {}", DiscordApi.describe(e));
			scheduleReconnect(resuming);
			return;
		} catch (IOException | RuntimeException e) {
			LOG.warn("discord: не удалось узнать адрес gateway: {}", DiscordApi.describe(e));
			scheduleReconnect(resuming);
			return;
		}
		try {
			Socket s = connector.connect(url, this);
			synchronized (this) {
				if (!running) {
					dead.add(s);
					s.close(1000, "server stopped");
					return;
				}
				socket = s;
			}
		} catch (IOException | RuntimeException e) {
			LOG.warn("discord: не удалось подключиться к gateway: {}", DiscordApi.describe(e));
			scheduleReconnect(resuming);
		}
	}

	// ---------- события транспорта ----------

	/** Полный текстовый кадр от gateway. */
	public synchronized void onText(Socket from, String json) {
		if (stale(from)) {
			return;
		}
		JsonObject payload;
		try {
			payload = JsonParser.parseString(json).getAsJsonObject();
		} catch (RuntimeException e) {
			LOG.warn("discord: нечитаемый кадр gateway");
			return;
		}
		int op = payload.has("op") ? payload.get("op").getAsInt() : -1;
		JsonElement d = payload.get("d");
		if (payload.has("s") && !payload.get("s").isJsonNull()) {
			seq = payload.get("s").getAsInt();
		}
		switch (op) {
			case 10 -> onHello(from, d.getAsJsonObject());
			case 11 -> {
				acked = true;
				failures = 0;
			}
			case 1 -> sendHeartbeat(from);
			case 7 -> {
				LOG.info("discord: gateway просит переподключиться");
				reconnect(true);
			}
			case 9 -> {
				boolean resumable = d != null && d.isJsonPrimitive() && d.getAsBoolean();
				LOG.warn("discord: сессия недействительна, {}", resumable ? "возобновляю" : "начинаю заново");
				if (!resumable) {
					sessionId = null;
					seq = null;
				}
				reconnect(resumable);
			}
			case 0 -> onDispatch(payload.has("t") && !payload.get("t").isJsonNull() ? payload.get("t").getAsString() : "",
					d != null && d.isJsonObject() ? d.getAsJsonObject() : new JsonObject());
			default -> {
			}
		}
	}

	public synchronized void onClose(Socket from, int code, String reason) {
		if (stale(from)) {
			return;
		}
		dead.add(from);
		socket = null;
		stopHeartbeat();
		if (!running) {
			return;
		}
		if (isFatalCode(code)) {
			LOG.error("discord: gateway закрыл соединение ({}): {} — бот остановлен", code, hint(code));
			fatal = true;
			running = false;
			return;
		}
		// 1000/1001 и 4007/4009 — сессия потеряна, нужен новый identify; остальное можно возобновить.
		boolean canResume = code != 1000 && code != 1001 && code != 4007 && code != 4009 && sessionId != null;
		LOG.warn("discord: соединение закрыто ({} {}), {}", code, DiscordApi.redact(reason == null ? "" : reason),
				canResume ? "возобновляю" : "подключаюсь заново");
		scheduleReconnect(canResume);
	}

	public synchronized void onError(Socket from, Throwable error) {
		if (stale(from)) {
			return;
		}
		LOG.warn("discord: ошибка соединения: {}", DiscordApi.redact(String.valueOf(error)));
		onClose(from, 1006, "error");
	}

	// ---------- протокол ----------

	private void onHello(Socket s, JsonObject d) {
		long interval = d.has("heartbeat_interval") ? d.get("heartbeat_interval").getAsLong() : 41_250;
		startHeartbeat(s, interval);
		if (resume && sessionId != null) {
			JsonObject body = new JsonObject();
			body.addProperty("token", token);
			body.addProperty("session_id", sessionId);
			body.addProperty("seq", seq);
			s.send(payload(6, body));
		} else {
			JsonObject properties = new JsonObject();
			properties.addProperty("os", System.getProperty("os.name", "unknown").toLowerCase(Locale.ROOT));
			properties.addProperty("browser", "modpack-bridge");
			properties.addProperty("device", "modpack-bridge");
			JsonObject body = new JsonObject();
			body.addProperty("token", token);
			body.addProperty("intents", INTENTS);
			body.add("properties", properties);
			s.send(payload(2, body));
		}
	}

	private void onDispatch(String type, JsonObject d) {
		switch (type) {
			case "READY" -> {
				sessionId = DiscordMessage.str(d, "session_id");
				String url = DiscordMessage.str(d, "resume_gateway_url");
				if (url != null) {
					resumeUrl = url;
				}
				failures = 0;
				JsonObject user = d.has("user") && d.get("user").isJsonObject() ? d.getAsJsonObject("user") : new JsonObject();
				String userId = DiscordMessage.str(user, "id");
				String username = DiscordMessage.str(user, "username");
				LOG.info("discord: подключён как {}", username == null ? "?" : username);
				try {
					listener.onReady(userId, username);
				} catch (RuntimeException e) {
					LOG.error("discord: ошибка обработчика READY", e);
				}
			}
			case "RESUMED" -> {
				failures = 0;
				LOG.info("discord: сессия возобновлена");
			}
			case "MESSAGE_CREATE" -> {
				try {
					listener.onMessage(DiscordMessage.parse(d));
				} catch (RuntimeException e) {
					LOG.error("discord: ошибка обработки сообщения", e);
				}
			}
			default -> {
			}
		}
	}

	private void startHeartbeat(Socket s, long intervalMillis) {
		stopHeartbeat();
		acked = true;
		if (!heartbeatTimer) {
			return;
		}
		long first = (long) (intervalMillis * ThreadLocalRandom.current().nextDouble());
		heartbeat = timer.scheduleAtFixedRate(() -> heartbeatTick(s), first, intervalMillis, TimeUnit.MILLISECONDS);
	}

	private void stopHeartbeat() {
		if (heartbeat != null) {
			heartbeat.cancel(false);
			heartbeat = null;
		}
	}

	synchronized void heartbeatTick(Socket s) {
		if (socket == null || s != socket) {
			return;
		}
		if (!acked) {
			LOG.warn("discord: gateway не ответил на heartbeat — переподключаюсь");
			reconnect(true);
			return;
		}
		acked = false;
		sendHeartbeat(s);
	}

	private void sendHeartbeat(Socket s) {
		JsonObject payload = new JsonObject();
		payload.addProperty("op", 1);
		if (seq == null) {
			payload.add("d", com.google.gson.JsonNull.INSTANCE);
		} else {
			payload.addProperty("d", seq);
		}
		s.send(payload.toString());
	}

	/** Закрыть текущее соединение и подключиться снова; resume — продолжить сессию, иначе identify. */
	private void reconnect(boolean resume) {
		stopHeartbeat();
		Socket s = socket;
		socket = null;
		if (s != null) {
			dead.add(s);
			try {
				// Не 1000: с кодом 1000 Discord считает сессию завершённой и не даст её возобновить.
				s.close(resume ? 4000 : 1000, "reconnect");
			} catch (RuntimeException e) {
				// уже закрыто
			}
		}
		scheduleReconnect(resume && sessionId != null);
	}

	private synchronized void scheduleReconnect(boolean resume) {
		this.resume = resume;
		if (!running || timer.isShutdown()) {
			return;
		}
		failures++;
		long delay = Math.min(60_000, reconnectBaseMillis << Math.min(failures - 1, 6));
		timer.schedule(this::connect, delay, TimeUnit.MILLISECONDS);
	}

	private static String payload(int op, JsonObject d) {
		JsonObject payload = new JsonObject();
		payload.addProperty("op", op);
		payload.add("d", d);
		return payload.toString();
	}

	static boolean isFatalCode(int code) {
		return code == 4004 || code == 4010 || code == 4011 || code == 4012 || code == 4013 || code == 4014;
	}

	static String hint(int code) {
		return switch (code) {
			case 4004 -> "неверный токен бота";
			case 4010, 4011 -> "неверные параметры шардинга";
			case 4012 -> "неподдерживаемая версия API";
			case 4013 -> "неверные intents";
			case 4014 -> "intents не разрешены: включите Message Content Intent на вкладке Bot в Discord Developer Portal";
			default -> "код " + code;
		};
	}

	// ---------- для тестов ----------

	synchronized String sessionId() {
		return sessionId;
	}

	synchronized Integer seq() {
		return seq;
	}

	synchronized boolean resumePending() {
		return resume;
	}

	synchronized boolean connected() {
		return socket != null;
	}

	// ---------- транспорт на java.net.http ----------

	/** WebSocket из JDK: кадры склеиваются до целого сообщения, отправки — по очереди (JDK не даёт слать параллельно). */
	public static final class JdkConnector implements Connector {
		private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

		@Override
		public Socket connect(String url, DiscordGateway gateway) throws IOException {
			JdkSocket socket = new JdkSocket();
			WebSocket.Listener listener = new WebSocket.Listener() {
				private final StringBuilder buffer = new StringBuilder();

				@Override
				public void onOpen(WebSocket webSocket) {
					// HELLO может прийти раньше, чем buildAsync вернёт WebSocket вызывающему, — сокет нужен уже здесь.
					socket.ws = webSocket;
					webSocket.request(1);
				}

				@Override
				public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
					buffer.append(data);
					if (last) {
						String text = buffer.toString();
						buffer.setLength(0);
						gateway.onText(socket, text);
					}
					webSocket.request(1);
					return null;
				}

				@Override
				public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
					gateway.onClose(socket, statusCode, reason);
					return null;
				}

				@Override
				public void onError(WebSocket webSocket, Throwable error) {
					gateway.onError(socket, error);
				}
			};
			try {
				socket.ws = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(20))
						.buildAsync(URI.create(url), listener).join();
			} catch (CompletionException e) {
				Throwable cause = e.getCause() == null ? e : e.getCause();
				throw new IOException(cause.getClass().getSimpleName() + ": " + cause.getMessage(), cause);
			}
			return socket;
		}

		private static final class JdkSocket implements Socket {
			volatile WebSocket ws;
			private CompletableFuture<?> pending = CompletableFuture.completedFuture(null);

			@Override
			public synchronized void send(String text) {
				WebSocket w = ws;
				if (w == null || w.isOutputClosed()) {
					return;
				}
				pending = pending.handle((ok, error) -> null).thenCompose(v -> w.sendText(text, true));
			}

			@Override
			public synchronized void close(int code, String reason) {
				WebSocket w = ws;
				if (w != null && !w.isOutputClosed()) {
					pending = pending.handle((ok, error) -> null).thenCompose(v -> w.sendClose(code, reason));
				}
			}
		}
	}
}
