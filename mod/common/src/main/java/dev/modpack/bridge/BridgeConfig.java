package dev.modpack.bridge;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * config/modpack-bridge.json — единственный конфиг: ключ API, Telegram, события.
 * Создаётся при первом запуске и перезаписывается при каждом старте (так появляются новые поля).
 * Закрыт от чтения ИИ: здесь секреты.
 */
public final class BridgeConfig {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().serializeNulls().create();

	public Llm llm = new Llm();
	public Telegram telegram = new Telegram();
	public Events events = new Events();
	/** Выгружать предметы и рецепты для ИИ при старте сервера и после /reload (нужно для инструментов pack). */
	public boolean export = true;

	public static final class Telegram {
		/** Токен бота от @BotFather; пусто — Telegram выключен. */
		public String token = "";
		/** Чаты, где бот отвечает (id группы отрицательный). Узнать: /chatid в чате с ботом. */
		public List<Long> allowedChatIds = new ArrayList<>();
		/** Куда слать события сервера и копии вопросов из игры; null — первый из allowedChatIds. */
		public Long eventsChatId;
		public Status status = new Status();

		public Long eventsChat() {
			if (eventsChatId != null) {
				return eventsChatId;
			}
			return allowedChatIds != null && !allowedChatIds.isEmpty() ? allowedChatIds.get(0) : null;
		}
	}

	/** Закреплённое сообщение со статусом сервера в чате событий; бот его обновляет. */
	public static final class Status {
		public boolean pinned = true;
		/** Адрес для подключения, показывается в сообщении. */
		public String address = "";
		/** Ссылка для кнопки «Открыть панель»; пусто — без кнопки. */
		public String panelUrl = "";
	}

	public static final class Llm {
		/** Бэкенд: пока только "anthropic" (Claude API). */
		public String provider = "anthropic";
		/** Ключ Claude API (console.anthropic.com). Пусто — берётся из переменной окружения ANTHROPIC_API_KEY. */
		public String apiKey = "";
		/** Свой адрес API (прокси); пусто — api.anthropic.com. */
		public String baseUrl = "";
		/** Название сборки для ИИ (пусто — «модпак»). Версию игры и число модов мод узнаёт сам. */
		public String packName = "";
		/** Заметки о сборке для ИИ: жанр, особенности, что важно знать (свободный текст). */
		public String packNotes = "";
		/** claude-opus-5-5 (умнее, дороже) | claude-sonnet-5-5 | claude-haiku-5-5 (дёшево); можно кратко: opus/sonnet/haiku. */
		public String model = "claude-opus-5-5";
		/** Глубина размышлений: low | medium | high | xhigh | max. */
		public String effort = "medium";
		/** Максимум запросов к API на один вопрос (каждый вызов инструмента — ход). */
		public int maxTurns = 30;
		/** Максимум токенов в одном ответе модели. */
		public int maxTokens = 16000;
		/** Сколько секунд ждать ответ целиком. */
		public int timeoutSeconds = 240;
		public int questionsPerUserPerDay = 50;
		/** Сколько вопросов обрабатывать одновременно. */
		public int maxParallel = 2;
		/** Разрешить модели искать в интернете (web_search/web_fetch, оплачивается отдельно). */
		public boolean webSearch = true;
		/** Серверный запасной вариант при отказе классификаторов безопасности (только у поддерживающих моделей). */
		public boolean fallbacks = true;

		/** Ключ из конфига или из окружения; null — ИИ выключен. Никогда не логировать. */
		public String resolveApiKey() {
			if (apiKey != null && !apiKey.isBlank()) {
				return apiKey.strip();
			}
			String env = System.getenv("ANTHROPIC_API_KEY");
			return env != null && !env.isBlank() ? env.strip() : null;
		}
	}

	public static final class Events {
		public boolean server = true;
		public boolean joinLeave = true;
		public boolean death = true;
		public boolean advancement = true;
		public boolean chat = true;
	}

	public static BridgeConfig loadOrCreate(Path path) throws IOException {
		BridgeConfig config = null;
		if (Files.exists(path)) {
			try {
				config = GSON.fromJson(Files.readString(path, StandardCharsets.UTF_8), BridgeConfig.class);
			} catch (JsonParseException e) {
				throw new IOException("cannot parse " + path + ": " + e.getMessage(), e);
			}
		}
		if (config == null) {
			config = new BridgeConfig();
		}
		if (config.telegram == null) {
			config.telegram = new Telegram();
		}
		if (config.telegram.allowedChatIds == null) {
			config.telegram.allowedChatIds = new ArrayList<>();
		}
		if (config.telegram.status == null) {
			config.telegram.status = new Status();
		}
		if (config.llm == null) {
			config.llm = new Llm();
		}
		if (config.events == null) {
			config.events = new Events();
		}
		// Перезаписываем всегда: так в файле появляются новые поля после обновления мода (а старые исчезают).
		Files.createDirectories(path.getParent());
		Files.writeString(path, GSON.toJson(config), StandardCharsets.UTF_8);
		return config;
	}
}
