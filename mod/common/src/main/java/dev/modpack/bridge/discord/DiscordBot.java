package dev.modpack.bridge.discord;

import dev.modpack.bridge.BridgeConfig;
import dev.modpack.bridge.knowledge.LiveServer;
import dev.modpack.bridge.llm.Assistant;
import dev.modpack.bridge.llm.DailyLimit;
import dev.modpack.bridge.llm.LlmImage;
import dev.modpack.bridge.llm.SessionStore;
import dev.modpack.bridge.notify.EventText;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Discord-бот: разные потоки — в разные каналы. События сервера → events, игровой чат ↔ chat,
 * вопросы к ИИ → ai (или chat, если ai не задан), статус сервера → status.
 * Входящие сообщения приходят из {@link DiscordGateway}; исходящие — через очередь в одном потоке
 * (порядок сохраняется); ответы ИИ — из рабочих потоков LLM.
 */
public final class DiscordBot implements Notifier, DiscordGateway.Listener {
	private static final Logger LOG = LoggerFactory.getLogger("modpack-bridge/discord");
	/** Пауза между частями длинного ответа и число попыток отправки (лимит частоты, разовые сбои сети). */
	static long chunkPauseMillis = 300;
	static final int SEND_ATTEMPTS = 4;
	private static final int SESSION_CAPACITY = 5000;
	private static final long SESSION_TTL_MS = 30L * 24 * 60 * 60 * 1000;
	private static final Pattern COMMAND = Pattern.compile("^[!/]([A-Za-z_]+)(?:\\s|$)");
	private static final Pattern MENTION = Pattern.compile("<@!?(\\d+)>");

	static final String HELP = "Я помощник по сборке **{pack}**.\n\n"
			+ "Как спросить:\n"
			+ "• написать в канал вопросов к ИИ (если он настроен) — там отвечаю на всё\n"
			+ "• `!ai как сделать …` или упомянуть меня в сообщении\n"
			+ "• ответить (reply) на мой ответ — продолжу разговор с контекстом\n"
			+ "• можно приложить скриншот\n\n"
			+ "Остальные сообщения канала чата пересылаются в игру.\n"
			+ "`!online` — кто сейчас на сервере.";

	/** Id каналов по потокам; пусто — поток выключен. */
	public record Channels(String events, String chat, String ai, String status) {
		public Channels {
			events = clean(events);
			chat = clean(chat);
			ai = clean(ai);
			status = clean(status);
		}

		public static Channels of(BridgeConfig.Discord.Channels c) {
			return new Channels(c.events, c.chat, c.ai, c.status);
		}

		private static String clean(String id) {
			return id == null ? "" : id.strip();
		}

		/** Куда идут вопросы к ИИ и копии вопросов из игры: ai, иначе chat. */
		public String aiTarget() {
			return !ai.isEmpty() ? ai : chat;
		}

		/** Канал, за которым бот следит (в остальных ничего не читает). */
		public boolean watches(String channelId) {
			return channelId != null && !channelId.isEmpty()
					&& (channelId.equals(events) || channelId.equals(chat) || channelId.equals(ai) || channelId.equals(status));
		}

		public boolean isEmpty() {
			return events.isEmpty() && chat.isEmpty() && ai.isEmpty() && status.isEmpty();
		}
	}

	public record Settings(Channels channels, int questionsPerUserPerDay, String packName) {
	}

	enum Route { IGNORE, QUESTION, RELAY, ONLINE, HELP }

	private final DiscordApi api;
	private final DiscordGateway gateway;
	private final Assistant assistant;
	private final Supplier<String> systemPrompt;
	private final Settings settings;
	private final LiveServer live;
	/** (from, text) → игровой чат; null — без моста. */
	private final BiConsumer<String, String> relayToGame;
	private final DailyLimit limit;
	/** "channelId:messageId" ответа бота → id сессии LLM, чтобы reply продолжал разговор. */
	private final SessionStore<String> sessions = new SessionStore<>(SESSION_CAPACITY, SESSION_TTL_MS);
	private final Set<String> busy = ConcurrentHashMap.newKeySet();
	private final ExecutorService sender;
	private final ScheduledExecutorService scheduler;
	private volatile StatusBoard status;
	private volatile String botUserId = "";

	/**
	 * @param token     токен бота для gateway (в логи не попадает)
	 * @param connector транспорт gateway; null — без входящих сообщений (только отправка; так в тестах)
	 */
	public DiscordBot(DiscordApi api, String token, DiscordGateway.Connector connector, Assistant assistant,
			Supplier<String> systemPrompt, Settings settings, LiveServer live, BiConsumer<String, String> relayToGame) {
		this.api = api;
		this.assistant = assistant;
		this.systemPrompt = systemPrompt;
		this.settings = settings;
		this.live = live;
		this.relayToGame = relayToGame;
		this.limit = new DailyLimit(settings.questionsPerUserPerDay());
		this.sender = Executors.newSingleThreadExecutor(r -> daemon(r, "modpack-bridge-discord-send"));
		this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "modpack-bridge-discord-timer"));
		this.gateway = connector == null ? null : new DiscordGateway(token, api::gatewayUrl, this, connector);
	}

	private static Thread daemon(Runnable r, String name) {
		Thread t = new Thread(r, name);
		t.setDaemon(true);
		return t;
	}

	/** Сообщение со статусом сервера (см. {@link DiscordStatus}); запускается и останавливается вместе с ботом. */
	public DiscordBot withStatus(StatusBoard board) {
		this.status = board;
		return this;
	}

	/** Для тестов: id пользователя-бота без READY. */
	void setBotUserId(String id) {
		botUserId = id == null ? "" : id;
	}

	@Override
	public String name() {
		return "Discord";
	}

	@Override
	public void start() {
		if (gateway != null) {
			gateway.start();
		}
		StatusBoard board = status;
		if (board != null) {
			daemon(board::start, "modpack-bridge-status-start").start();
		}
	}

	@Override
	public void stop() {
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
		if (gateway != null) {
			gateway.stop();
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

	@Override
	public void onEvent(ServerEvent event, boolean announce) {
		if (announce) {
			String channel = event.isChat() ? settings.channels().chat() : settings.channels().events();
			String text = EventText.format(event, DiscordFormat.MARKUP);
			if (!channel.isEmpty() && text != null) {
				enqueue(() -> send(channel, text, null));
			}
		}
		StatusBoard board = status;
		if (board != null) {
			board.onEvent(event.kind());
		}
	}

	@Override
	public void mirrorGameQuestion(String player, String question, String answer, String sessionId) {
		String channel = settings.channels().aiTarget();
		if (channel.isEmpty()) {
			return;
		}
		enqueue(() -> {
			String posted = send(channel, "🎮 **" + DiscordFormat.escape(player) + "** спросил в игре: *"
					+ DiscordFormat.escape(DiscordFormat.clip(question, 1500)) + "*", null);
			if (posted != null) {
				// С сессией: reply на этот ответ продолжит разговор, начатый в игре.
				sendAnswer(channel, posted, answer, sessionId);
			}
		});
	}

	/** Блокирующая отправка; возвращает id сообщения или null. */
	String send(String channelId, String text, String replyTo) {
		try {
			return withRetry(() -> api.createMessage(channelId, text, replyTo, null)).get("id").getAsString();
		} catch (DiscordApi.ApiException e) {
			if (e.isForbidden()) {
				LOG.error("discord: нет доступа к каналу {} (права Send Messages / View Channel): {}", channelId, e.description);
			} else {
				LOG.error("discord: не удалось отправить сообщение в {}: {}", channelId, DiscordApi.describe(e));
			}
			return null;
		} catch (Exception e) {
			LOG.error("discord: не удалось отправить сообщение в {}: {}", channelId, DiscordApi.describe(e));
			return null;
		}
	}

	// ---------- входящие ----------

	@Override
	public void onReady(String userId, String username) {
		botUserId = userId == null ? "" : userId;
		Channels c = settings.channels();
		LOG.info("discord: каналы — события: {}, чат: {}, ИИ: {}, статус: {}", or(c.events()), or(c.chat()),
				or(c.ai()), or(c.status()));
	}

	private static String or(String id) {
		return id.isEmpty() ? "нет" : id;
	}

	@Override
	public void onMessage(DiscordMessage m) {
		if (m.fromBot() || (m.authorId() != null && m.authorId().equals(botUserId))) {
			return;
		}
		switch (route(m)) {
			case ONLINE -> reply(m, online());
			case HELP -> reply(m, HELP.replace("{pack}",
					DiscordFormat.escape(settings.packName() == null || settings.packName().isEmpty() ? "Minecraft" : settings.packName())));
			case QUESTION -> answer(m, questionText(m));
			case RELAY -> relayToGame(m);
			default -> {
			}
		}
	}

	/**
	 * Куда идёт сообщение: команда — по имени; в канале ИИ любое сообщение — вопрос; упоминание бота или reply
	 * на его ответ — вопрос в любом нашем канале; остальное из канала чата — в игру.
	 */
	Route route(DiscordMessage m) {
		Channels c = settings.channels();
		if (!c.watches(m.channelId())) {
			return Route.IGNORE;
		}
		String command = command(m.content());
		if (command != null) {
			switch (command) {
				case "online":
					return Route.ONLINE;
				case "help", "start":
					return Route.HELP;
				case "ai":
					return Route.QUESTION;
				default:
					break;
			}
		}
		if (m.channelId().equals(c.ai())) {
			return Route.QUESTION;
		}
		boolean repliedToAnswer = m.reference() != null
				&& (sessions.get(key(m.channelId(), m.reference().messageId())) != null
				|| (!botUserId.isEmpty() && botUserId.equals(m.reference().authorId())));
		if (m.mentions(botUserId) || repliedToAnswer) {
			return Route.QUESTION;
		}
		return m.channelId().equals(c.chat()) ? Route.RELAY : Route.IGNORE;
	}

	/** Имя команды из "!cmd args" или "/cmd args", иначе null. */
	static String command(String text) {
		if (text == null) {
			return null;
		}
		Matcher m = COMMAND.matcher(text.strip());
		return m.find() ? m.group(1).toLowerCase(Locale.ROOT) : null;
	}

	/** Текст вопроса без команды и без упоминания бота. */
	String questionText(DiscordMessage m) {
		String text = m.content().strip();
		Matcher command = COMMAND.matcher(text);
		if (command.find() && "ai".equals(command.group(1).toLowerCase(Locale.ROOT))) {
			text = text.substring(command.end()).strip();
		}
		if (!botUserId.isEmpty()) {
			text = text.replace("<@" + botUserId + ">", "").replace("<@!" + botUserId + ">", "");
		}
		return text.strip();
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
			return "Не удалось узнать: " + DiscordFormat.escape(String.valueOf(e.getMessage()));
		}
		String header = "🟢 Онлайн " + players.size() + "/" + (max > 0 ? String.valueOf(max) : "?");
		if (players.isEmpty()) {
			return header;
		}
		List<String> escaped = new ArrayList<>();
		for (String p : players) {
			escaped.add(DiscordFormat.escape(p));
		}
		return header + ": " + String.join(", ", escaped);
	}

	// ---------- вопрос → ответ ----------

	private void answer(DiscordMessage m, String rawQuestion) {
		if (assistant == null) {
			reply(m, "ИИ не настроен: в config/modpack-bridge.json нет ключа API (llm.apiKey).");
			return;
		}
		String question = rawQuestion;
		List<LlmImage> images = images(m.images());
		String sessionId = m.reference() == null ? null : sessions.get(key(m.channelId(), m.reference().messageId()));
		if (m.reference() != null && sessionId == null && m.reference().content() != null
				&& !m.reference().content().isBlank()) {
			// Ответ на чужое сообщение: берём его как контекст.
			question = ("Контекст — сообщение, на которое отвечают:\n«" + m.reference().content() + "»\n\n" + question).strip();
		}
		if (question.isEmpty() && images.isEmpty()) {
			reply(m, "Напиши вопрос, например: `!ai с чего начать?`");
			return;
		}
		String userId = m.authorId() == null ? "?" : m.authorId();
		if (busy.contains(userId)) {
			reply(m, "Я ещё думаю над твоим прошлым вопросом, подожди немного 🙂");
			return;
		}
		if (!limit.tryAcquire(userId)) {
			reply(m, "На сегодня лимит вопросов (" + limit.perDay() + ") исчерпан, приходи завтра.");
			return;
		}
		busy.add(userId);
		LOG.info("discord: вопрос от {} ({}): {}", m.label(), userId,
				question.length() > 200 ? question.substring(0, 200) : question);
		String prompt = "Вопрос от игрока " + m.label() + ":\n" + (question.isEmpty() ? "Что на скриншоте?" : question);
		ScheduledFuture<?> typing = scheduler.scheduleAtFixedRate(() -> {
			try {
				api.triggerTyping(m.channelId());
			} catch (Exception e) {
				// индикатор набора — косметика
			}
		}, 0, 8, TimeUnit.SECONDS);
		assistant.askAsync(prompt, systemPrompt.get(), images, sessionId, answer -> {
			typing.cancel(false);
			try {
				sendAnswer(m.channelId(), m.id(), answer.text(), answer.sessionId());
			} finally {
				busy.remove(userId);
			}
		});
	}

	private void relayToGame(DiscordMessage m) {
		if (relayToGame == null) {
			return;
		}
		String text = relayText(m);
		if (text != null) {
			relayToGame.accept(m.label(), text);
		}
	}

	/** Текст для игрового чата; вложения — пометкой. null — пересылать нечего. */
	static String relayText(DiscordMessage m) {
		String text = m.content().strip();
		String label;
		if (!m.images().isEmpty()) {
			label = "[фото]";
		} else if (m.sticker()) {
			label = "[стикер]";
		} else if (!m.attachments().isEmpty()) {
			label = "[файл]";
		} else {
			label = "";
		}
		String combined = (label + " " + text).strip();
		return combined.isEmpty() ? null : combined;
	}

	private void reply(DiscordMessage m, String text) {
		enqueue(() -> send(m.channelId(), text, m.id()));
	}

	/** Ответ цепочкой сообщений: первое — reply на вопрос, у каждого своя связь с сессией. Блокирующий. */
	void sendAnswer(String channelId, String replyTo, String text, String sessionId) {
		List<String> chunks = DiscordFormat.render(text);
		for (int number = 0; number < chunks.size(); number++) {
			String chunk = chunks.get(number);
			if (number > 0 && chunkPauseMillis > 0) {
				try {
					Thread.sleep(chunkPauseMillis);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return;
				}
			}
			String id;
			try {
				String ref = number == 0 ? replyTo : null;
				id = withRetry(() -> api.createMessage(channelId, chunk, ref, null)).get("id").getAsString();
			} catch (Exception e) {
				LOG.error("discord: не удалось отправить часть {}/{} ответа: {}", number + 1, chunks.size(),
						DiscordApi.describe(e));
				return;
			}
			if (sessionId != null) {
				sessions.put(key(channelId, id), sessionId);
			}
		}
	}

	private List<LlmImage> images(List<DiscordMessage.Attachment> attachments) {
		List<LlmImage> out = new ArrayList<>();
		for (DiscordMessage.Attachment a : attachments) {
			if (out.size() >= 4 || a.url() == null) {
				break;
			}
			try {
				out.add(new LlmImage(api.download(a.url()), a.contentType().split(";")[0].strip()));
			} catch (Exception e) {
				LOG.warn("discord: не удалось скачать картинку: {}", DiscordApi.describe(e));
			}
		}
		return out;
	}

	interface Call<T> {
		T run() throws IOException, InterruptedException;
	}

	/** Отправка с повтором: при 429 ждём retry_after; при 5xx и сбое сети — нарастающая пауза. */
	static <T> T withRetry(Call<T> call) throws IOException, InterruptedException {
		for (int attempt = 1; ; attempt++) {
			try {
				return call.run();
			} catch (DiscordApi.ApiException e) {
				if (attempt == SEND_ATTEMPTS || !(e.isRateLimited() || e.isServerError())) {
					throw e;
				}
				if (e.isRateLimited()) {
					LOG.warn("discord: лимит частоты, жду {} с", String.format(Locale.ROOT, "%.1f", e.retryAfter));
					Thread.sleep((long) (e.retryAfter * 1000) + 250);
				} else {
					Thread.sleep(attempt * 2000L);
				}
			} catch (DiscordApi.NetworkException e) {
				if (attempt == SEND_ATTEMPTS) {
					throw e;
				}
				Thread.sleep(attempt * 2000L);
			}
		}
	}

	static String key(String channelId, String messageId) {
		return channelId + ":" + messageId;
	}

	/** Для тестов: id сессии, привязанный к сообщению бота. */
	String sessionFor(String channelId, String messageId) {
		return sessions.get(key(channelId, messageId));
	}
}
