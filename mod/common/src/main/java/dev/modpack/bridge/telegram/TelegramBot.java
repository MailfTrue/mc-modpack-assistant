package dev.modpack.bridge.telegram;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.modpack.bridge.knowledge.LiveServer;
import dev.modpack.bridge.llm.Assistant;
import dev.modpack.bridge.llm.DailyLimit;
import dev.modpack.bridge.llm.LlmAnswer;
import dev.modpack.bridge.llm.LlmImage;
import dev.modpack.bridge.llm.SessionStore;
import dev.modpack.bridge.notify.Notifier;
import dev.modpack.bridge.notify.ServerEvent;
import dev.modpack.bridge.notify.StatusBoard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * Telegram-бот на long polling: вопросы к ИИ, события сервера и мост чата Telegram ↔ игра.
 * Опрос — в своём потоке; отправка событий — через очередь (порядок сохраняется); ответы ИИ — из рабочих потоков LLM.
 */
public final class TelegramBot implements Notifier {
	private static final Logger LOG = LoggerFactory.getLogger("modpack-bridge/telegram");
	/** Пауза между частями длинного ответа и повторы отправки (лимит частоты Telegram, разовые сбои сети). */
	static long chunkPauseMillis = 400;
	static final int SEND_ATTEMPTS = 4;
	private static final int SESSION_CAPACITY = 5000;
	private static final long SESSION_TTL_MS = 30L * 24 * 60 * 60 * 1000;

	static final String HELP = "Я помощник по сборке <b>{pack}</b>.\n\n"
			+ "Как спросить:\n"
			+ "• <code>/ai как сделать …</code>\n"
			+ "• упомянуть меня в сообщении\n"
			+ "• ответить (reply) на мой ответ — продолжу разговор с контекстом\n"
			+ "• можно приложить скриншот\n\n"
			+ "Остальные сообщения группы пересылаются в игровой чат.\n"
			+ "<code>/online</code> — кто сейчас на сервере\n"
			+ "<code>/chatid</code> — показать id этого чата.";

	public record Settings(Set<Long> allowedChatIds, Long eventsChatId, int questionsPerUserPerDay, String packName) {
	}

	private final TelegramApi api;
	private final Assistant assistant;
	private final Supplier<String> systemPrompt;
	private final Settings settings;
	private final LiveServer live;
	/** (from, text) → игровой чат; null — без моста. */
	private final BiConsumer<String, String> relayToGame;
	private final DailyLimit limit;
	/** "chatId:messageId" ответа бота → id сессии LLM, чтобы reply продолжал разговор. */
	private final SessionStore<String> sessions = new SessionStore<>(SESSION_CAPACITY, SESSION_TTL_MS);
	private final Set<Long> busy = ConcurrentHashMap.newKeySet();
	private final ExecutorService sender;
	private final ScheduledExecutorService scheduler;
	private volatile Thread poller;
	private volatile boolean running;
	private volatile long meId;
	private volatile String meUsername = "";
	/** Закреплённое сообщение со статусом в чате событий; null — не ведём. */
	private volatile StatusBoard status;

	public TelegramBot(TelegramApi api, Assistant assistant, Supplier<String> systemPrompt, Settings settings,
			LiveServer live, BiConsumer<String, String> relayToGame) {
		this.api = api;
		this.assistant = assistant;
		this.systemPrompt = systemPrompt;
		this.settings = settings;
		this.live = live;
		this.relayToGame = relayToGame;
		this.limit = new DailyLimit(settings.questionsPerUserPerDay());
		this.sender = Executors.newSingleThreadExecutor(r -> daemon(r, "modpack-bridge-telegram-send"));
		this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "modpack-bridge-telegram-timer"));
	}

	private static Thread daemon(Runnable r, String name) {
		Thread t = new Thread(r, name);
		t.setDaemon(true);
		return t;
	}

	/** Статус сервера (см. {@link TelegramStatus}): бот запускает и останавливает его вместе с собой. */
	public TelegramBot withStatus(StatusBoard board) {
		this.status = board;
		return this;
	}

	@Override
	public String name() {
		return "Telegram";
	}

	@Override
	public void start() {
		running = true;
		poller = daemon(this::pollLoop, "modpack-bridge-telegram-poll");
		poller.start();
		StatusBoard board = status;
		if (board != null) {
			daemon(board::start, "modpack-bridge-status-start").start();
		}
	}

	@Override
	public void stop() {
		running = false;
		StatusBoard board = status;
		if (board != null) {
			Thread t = daemon(() -> board.stop(true), "modpack-bridge-status-stop");
			t.start();
			try {
				t.join(5000);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
		Thread p = poller;
		if (p != null) {
			p.interrupt();
		}
		sender.shutdown();
		try {
			sender.awaitTermination(5, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		scheduler.shutdownNow();
	}

	/** Выполнить в потоке отправки (последовательно с остальными сообщениями бота). */
	public void enqueue(Runnable task) {
		if (!sender.isShutdown()) {
			sender.execute(task);
		}
	}

	/** Сообщение в чат событий сервера (асинхронно, в порядке вызова). */
	public void notify(String html, boolean silent) {
		if (settings.eventsChatId() == null || html == null) {
			return;
		}
		enqueue(() -> notifyNow(html, silent));
	}

	/** Блокирующая отправка в чат событий; возвращает message_id или null. */
	Integer notifyNow(String html, boolean silent) {
		if (settings.eventsChatId() == null) {
			return null;
		}
		try {
			JsonObject sent = withRetry(() -> api.sendMessage(settings.eventsChatId(), html, "HTML", null, silent, null));
			return sent.get("message_id").getAsInt();
		} catch (Exception e) {
			LOG.error("telegram: не удалось отправить событие: {}", TelegramApi.describe(e));
			return null;
		}
	}

	@Override
	public void onEvent(ServerEvent event, boolean announce) {
		if (announce) {
			// События сервера — со звуком; ответы бота — без.
			notify(Events.format(event), false);
		}
		StatusBoard board = status;
		if (board != null) {
			board.onEvent(event.kind());
		}
	}

	/** Копия вопроса /ai из игры и ответа на него (асинхронно). */
	@Override
	public void mirrorGameQuestion(String player, String question, String answer, String sessionId) {
		if (settings.eventsChatId() == null) {
			return;
		}
		enqueue(() -> {
			Integer posted = notifyNow("🎮 <b>" + TelegramFormat.escape(player) + "</b> спросил в игре: <i>"
					+ TelegramFormat.escape(question) + "</i>", true);
			if (posted != null) {
				// С сессией: reply на этот ответ продолжит разговор, начатый в игре.
				sendAnswer(settings.eventsChatId(), posted, answer, sessionId, true);
			}
		});
	}

	// ---------- опрос ----------

	private void pollLoop() {
		long offset = 0;
		int failures = 0;
		while (running) {
			try {
				if (meId == 0) {
					JsonObject me = api.getMe();
					meId = me.get("id").getAsLong();
					meUsername = me.has("username") ? me.get("username").getAsString() : "";
					LOG.info("telegram: бот @{}, разрешённые чаты: {}", meUsername,
							settings.allowedChatIds().isEmpty() ? "нет" : settings.allowedChatIds());
					if (settings.allowedChatIds().isEmpty()) {
						LOG.warn("telegram: allowedChatIds пуст — бот отвечает только на /chatid");
					}
				}
				JsonArray updates = api.getUpdates(offset);
				failures = 0;
				for (JsonElement element : updates) {
					JsonObject update = element.getAsJsonObject();
					offset = Math.max(offset, update.get("update_id").getAsLong() + 1);
					if (update.has("message")) {
						try {
							onMessage(update.getAsJsonObject("message"));
						} catch (RuntimeException e) {
							LOG.error("telegram: ошибка обработки сообщения", e);
						}
					}
				}
			} catch (InterruptedException e) {
				return;
			} catch (TelegramApi.ApiException e) {
				if (e.code == 401) {
					LOG.error("telegram: неверный токен бота — бот остановлен");
					return;
				}
				if (e.code == 409) {
					LOG.error("telegram: другой экземпляр бота уже опрашивает этот токен (409) — остановите его или старый brain");
				} else {
					LOG.warn("telegram: ошибка опроса: {}", TelegramApi.describe(e));
				}
				if (!sleep(Math.max(5, e.retryAfter))) {
					return;
				}
			} catch (IOException | RuntimeException e) {
				failures++;
				LOG.warn("telegram: сеть недоступна ({}), повтор через {} с", TelegramApi.describe(e),
						Math.min(60, 2 * failures));
				if (!sleep(Math.min(60, 2 * failures))) {
					return;
				}
			}
		}
	}

	private static boolean sleep(long seconds) {
		try {
			Thread.sleep(seconds * 1000);
			return true;
		} catch (InterruptedException e) {
			return false;
		}
	}

	// ---------- маршрутизация ----------

	record Incoming(long chatId, String chatType, int messageId, JsonObject from, String text, JsonObject raw,
			JsonObject replyTo) {
		String fullName() {
			if (from == null) {
				return "?";
			}
			String first = from.has("first_name") ? from.get("first_name").getAsString() : "";
			String last = from.has("last_name") ? from.get("last_name").getAsString() : "";
			return (first + " " + last).strip();
		}

		long userId() {
			return from != null && from.has("id") ? from.get("id").getAsLong() : 0;
		}

		boolean fromBot() {
			return from != null && from.has("is_bot") && from.get("is_bot").getAsBoolean();
		}
	}

	static Incoming incoming(JsonObject message) {
		JsonObject chat = message.getAsJsonObject("chat");
		String text = message.has("text") ? message.get("text").getAsString()
				: message.has("caption") ? message.get("caption").getAsString() : "";
		return new Incoming(chat.get("id").getAsLong(), chat.has("type") ? chat.get("type").getAsString() : "",
				message.get("message_id").getAsInt(), message.has("from") ? message.getAsJsonObject("from") : null,
				text, message, message.has("reply_to_message") ? message.getAsJsonObject("reply_to_message") : null);
	}

	void onMessage(JsonObject message) {
		Incoming in = incoming(message);
		String command = command(in.text());
		if ("chatid".equals(command)) {
			reply(in, "id этого чата: <code>" + in.chatId() + "</code>");
			return;
		}
		if (!settings.allowedChatIds().contains(in.chatId())) {
			return;
		}
		switch (command == null ? "" : command) {
			case "start", "help" -> reply(in, HELP.replace("{pack}",
					TelegramFormat.escape(settings.packName().isEmpty() ? "Minecraft" : settings.packName())));
			case "online" -> reply(in, online());
			case "ai" -> answer(in, args(in.text()));
			default -> maybeQuestion(in);
		}
	}

	/** Имя команды из "/cmd@bot args" или null. */
	String command(String text) {
		if (text == null || !text.startsWith("/")) {
			return null;
		}
		int end = text.indexOf(' ');
		String head = (end < 0 ? text : text.substring(0, end)).substring(1);
		int at = head.indexOf('@');
		if (at >= 0) {
			String bot = head.substring(at + 1);
			if (!meUsername.isEmpty() && !bot.equalsIgnoreCase(meUsername)) {
				return null;
			}
			head = head.substring(0, at);
		}
		return head.isEmpty() ? null : head.toLowerCase(Locale.ROOT);
	}

	private static String args(String text) {
		int end = text.indexOf(' ');
		return end < 0 ? "" : text.substring(end + 1).strip();
	}

	private String online() {
		if (live == null || !live.connected()) {
			return "🔴 Сервер офлайн";
		}
		List<String> players;
		int max;
		try {
			players = live.online();
			max = live.maxPlayers();
		} catch (RuntimeException e) {
			return "Не удалось узнать: " + TelegramFormat.escape(String.valueOf(e.getMessage()));
		}
		String header = "🟢 Онлайн " + players.size() + "/" + (max > 0 ? String.valueOf(max) : "?");
		if (players.isEmpty()) {
			return header;
		}
		List<String> escaped = new ArrayList<>();
		for (String p : players) {
			escaped.add(TelegramFormat.escape(p));
		}
		return header + ": " + String.join(", ", escaped);
	}

	/** Упоминание бота, reply на его ответ или личка — вопрос ИИ; остальное из группы — в игровой чат. */
	private void maybeQuestion(Incoming in) {
		String text = in.text();
		String mention = meUsername.isEmpty() ? null : "@" + meUsername;
		boolean repliedToAnswer = in.replyTo() != null
				&& sessions.get(key(in.chatId(), in.replyTo().get("message_id").getAsInt())) != null;
		boolean isPrivate = "private".equals(in.chatType());
		boolean mentioned = mention != null && text.toLowerCase(Locale.ROOT).contains(mention.toLowerCase(Locale.ROOT));
		if (!(mentioned || repliedToAnswer || isPrivate)) {
			relayToGame(in);
			return;
		}
		if (mention != null) {
			text = text.replaceAll("(?i)" + java.util.regex.Pattern.quote(mention), "");
		}
		answer(in, text.strip());
	}

	// ---------- вопрос → ответ ----------

	private void answer(Incoming in, String rawQuestion) {
		if (in.from() == null) {
			return;
		}
		if (assistant == null) {
			reply(in, "ИИ не настроен: в config/modpack-bridge.json нет ключа API (llm.apiKey).");
			return;
		}
		String question = rawQuestion;
		List<LlmImage> images = images(in.raw());
		String sessionId = in.replyTo() != null
				? sessions.get(key(in.chatId(), in.replyTo().get("message_id").getAsInt())) : null;
		if (in.replyTo() != null && sessionId == null) {
			// Ответ на чужое сообщение: берём его как контекст (и картинку оттуда).
			JsonObject reply = in.replyTo();
			String quoted = reply.has("text") ? reply.get("text").getAsString()
					: reply.has("caption") ? reply.get("caption").getAsString() : "";
			if (!quoted.isEmpty()) {
				question = ("Контекст — сообщение, на которое отвечают:\n«" + quoted + "»\n\n" + question).strip();
			}
			images = new ArrayList<>(images);
			images.addAll(images(reply));
		}
		if (question.isEmpty() && images.isEmpty()) {
			reply(in, "Напиши вопрос после /ai, например: <code>/ai с чего начать?</code>");
			return;
		}
		long userId = in.userId();
		if (busy.contains(userId)) {
			reply(in, "Я ещё думаю над твоим прошлым вопросом, подожди немного 🙂");
			return;
		}
		if (!limit.tryAcquire(Long.toString(userId))) {
			reply(in, "На сегодня лимит вопросов (" + limit.perDay() + ") исчерпан, приходи завтра.");
			return;
		}
		busy.add(userId);
		LOG.info("telegram: вопрос от {} ({}): {}", in.fullName(), userId,
				question.length() > 200 ? question.substring(0, 200) : question);
		String prompt = "Вопрос от игрока " + in.fullName() + ":\n" + (question.isEmpty() ? "Что на скриншоте?" : question);
		ScheduledFuture<?> typing = scheduler.scheduleAtFixedRate(() -> {
			try {
				api.sendChatAction(in.chatId(), "typing");
			} catch (Exception e) {
				// индикатор набора — косметика
			}
		}, 0, 4, TimeUnit.SECONDS);
		List<LlmImage> finalImages = images;
		assistant.askAsync(prompt, systemPrompt.get(), finalImages, sessionId, answer -> {
			typing.cancel(false);
			try {
				sendAnswer(in.chatId(), in.messageId(), answer.text(), answer.sessionId(), true);
			} finally {
				busy.remove(userId);
			}
		});
	}

	private void relayToGame(Incoming in) {
		if (relayToGame == null || settings.eventsChatId() == null || in.chatId() != settings.eventsChatId()
				|| in.from() == null || in.fromBot()) {
			return;
		}
		String text = relayText(in.raw());
		if (text != null) {
			relayToGame.accept(in.fullName(), text);
		}
	}

	/** Текст для игрового чата; вложения — пометкой. null — пересылать нечего. */
	static String relayText(JsonObject message) {
		String text = (message.has("text") ? message.get("text").getAsString()
				: message.has("caption") ? message.get("caption").getAsString() : "").strip();
		String label;
		if (message.has("photo")) {
			label = "[фото]";
		} else if (message.has("sticker")) {
			JsonObject sticker = message.getAsJsonObject("sticker");
			String emoji = sticker.has("emoji") ? sticker.get("emoji").getAsString() : "";
			label = ("[стикер " + emoji + "]").replace(" ]", "]");
		} else if (message.has("voice") || message.has("video_note")) {
			label = "[голосовое]";
		} else if (message.has("video") || message.has("animation")) {
			label = "[видео]";
		} else if (message.has("document")) {
			label = "[файл]";
		} else {
			label = "";
		}
		String combined = (label + " " + text).strip();
		return combined.isEmpty() ? null : combined;
	}

	private void reply(Incoming in, String html) {
		enqueue(() -> {
			try {
				withRetry(() -> api.sendMessage(in.chatId(), html, "HTML", in.messageId(), true, null));
			} catch (Exception e) {
				LOG.error("telegram: не удалось ответить: {}", TelegramApi.describe(e));
			}
		});
	}

	/** Ответ цепочкой сообщений: каждый кусок — reply на предыдущий, у каждого своя связь с сессией. Блокирующий. */
	void sendAnswer(long chatId, int replyTo, String text, String sessionId, boolean silent) {
		int target = replyTo;
		List<String> chunks = TelegramFormat.render(text);
		for (int number = 0; number < chunks.size(); number++) {
			String chunk = chunks.get(number);
			if (number > 0 && chunkPauseMillis > 0) {
				try {
					Thread.sleep(chunkPauseMillis); // не упираться в лимит частоты Telegram
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return;
				}
			}
			List<Integer> sentIds = new ArrayList<>();
			try {
				int t = target;
				sentIds.add(withRetry(() -> api.sendMessage(chatId, chunk, "HTML", t, silent, null)).get("message_id").getAsInt());
			} catch (TelegramApi.ApiException e) {
				if (!e.isBadRequest()) {
					LOG.error("telegram: не удалось отправить часть {}/{} ответа: {}", number + 1, chunks.size(), e.description);
					return;
				}
				LOG.warn("telegram: HTML не принят ({}), шлю как текст", e.description);
				try {
					for (String part : TelegramFormat.splitPlain(TelegramFormat.stripTags(chunk))) {
						int t = target;
						int id = withRetry(() -> api.sendMessage(chatId, part, null, t, silent, null)).get("message_id").getAsInt();
						sentIds.add(id);
						target = id;
					}
				} catch (Exception e2) {
					LOG.error("telegram: не удалось отправить часть {}/{} ответа: {}", number + 1, chunks.size(),
							TelegramApi.describe(e2));
					return;
				}
			} catch (Exception e) {
				LOG.error("telegram: не удалось отправить часть {}/{} ответа: {}", number + 1, chunks.size(),
						TelegramApi.describe(e));
				return;
			}
			for (int id : sentIds) {
				if (sessionId != null) {
					sessions.put(key(chatId, id), sessionId);
				}
			}
			target = sentIds.get(sentIds.size() - 1);
		}
	}

	private List<LlmImage> images(JsonObject message) {
		String fileId = null;
		String mediaType = "image/jpeg";
		if (message.has("photo") && message.get("photo").isJsonArray() && message.getAsJsonArray("photo").size() > 0) {
			JsonArray photos = message.getAsJsonArray("photo");
			fileId = photos.get(photos.size() - 1).getAsJsonObject().get("file_id").getAsString();
		} else if (message.has("document")) {
			JsonObject doc = message.getAsJsonObject("document");
			String mime = doc.has("mime_type") ? doc.get("mime_type").getAsString() : "";
			if (mime.startsWith("image/")) {
				fileId = doc.get("file_id").getAsString();
				mediaType = mime;
			}
		}
		if (fileId == null) {
			return List.of();
		}
		try {
			return List.of(new LlmImage(api.download(fileId), mediaType));
		} catch (Exception e) {
			LOG.warn("telegram: не удалось скачать картинку: {}", TelegramApi.describe(e));
			return List.of();
		}
	}

	interface Call<T> {
		T run() throws IOException, InterruptedException;
	}

	/** Отправка с повтором: при 429 ждём, сколько сказал Telegram; при сбое сети — нарастающая пауза. */
	static <T> T withRetry(Call<T> call) throws IOException, InterruptedException {
		for (int attempt = 1; ; attempt++) {
			try {
				return call.run();
			} catch (TelegramApi.ApiException e) {
				if (!e.isRetryAfter() || attempt == SEND_ATTEMPTS) {
					throw e;
				}
				LOG.warn("telegram: лимит частоты, жду {} с", e.retryAfter);
				Thread.sleep(e.retryAfter * 1000L + 500);
			} catch (TelegramApi.NetworkException e) {
				if (attempt == SEND_ATTEMPTS) {
					throw e;
				}
				Thread.sleep(attempt * 2000L);
			}
		}
	}

	static String key(long chatId, int messageId) {
		return chatId + ":" + messageId;
	}

	/** Для тестов: id сессии, привязанный к сообщению бота. */
	String sessionFor(long chatId, int messageId) {
		return sessions.get(key(chatId, messageId));
	}
}
