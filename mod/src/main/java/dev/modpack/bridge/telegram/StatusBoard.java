package dev.modpack.bridge.telegram;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.modpack.bridge.knowledge.LiveServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Закреплённое сообщение со статусом сервера: одно на чат, бот его редактирует, а не пишет заново. */
public final class StatusBoard {
	private static final Logger LOG = LoggerFactory.getLogger("modpack-bridge/status");
	/** id закреплённого сообщения переживает перезапуски — иначе каждый старт сервера плодил бы новое. */
	public static final String STATE_FILE = "modpack-bridge/status-message.json";
	/** Сверка со списком игроков на сервере — на случай пропущенных событий. */
	static long refreshSeconds = 5 * 60;
	static long firstRefreshSeconds = 15;
	/** Вход/выход: игрок попадает в список (и пропадает из него) чуть позже события. */
	static long eventDelayMillis = 2000;

	public enum Phase { STARTING, ONLINE, OFFLINE }

	public record ServerState(Phase phase, List<String> players, Integer maxPlayers) {
		public static ServerState starting() {
			return new ServerState(Phase.STARTING, List.of(), null);
		}

		public static ServerState offline() {
			return new ServerState(Phase.OFFLINE, List.of(), null);
		}
	}

	public static String render(ServerState state, String pack, String address) {
		List<String> lines = new ArrayList<>();
		if (state.phase() == Phase.ONLINE) {
			lines.add("🟢 <b>Сервер онлайн</b>");
			String count = state.maxPlayers() != null && state.maxPlayers() > 0
					? state.players().size() + "/" + state.maxPlayers() : String.valueOf(state.players().size());
			List<String> sorted = new ArrayList<>(state.players());
			sorted.sort(Comparator.comparing(s -> s.toLowerCase(Locale.ROOT)));
			List<String> names = new ArrayList<>();
			for (String p : sorted) {
				names.add(TelegramFormat.escape(p));
			}
			lines.add("👥 Игроки " + count + (names.isEmpty() ? " — никого" : ": " + String.join(", ", names)));
		} else if (state.phase() == Phase.STARTING) {
			lines.add("🟡 <b>Сервер запускается…</b>");
		} else {
			lines.add("🔴 <b>Сервер выключен</b>");
		}
		if (address != null && !address.isEmpty()) {
			lines.add("🌐 Адрес: <code>" + TelegramFormat.escape(address) + "</code>");
		}
		if (pack != null && !pack.isEmpty()) {
			lines.add("🧩 " + TelegramFormat.escape(pack));
		}
		return String.join("\n", lines);
	}

	public static JsonObject keyboard(String panelUrl) {
		if (panelUrl == null || panelUrl.isEmpty()) {
			return null;
		}
		JsonObject button = new JsonObject();
		button.addProperty("text", "Открыть панель");
		button.addProperty("url", panelUrl);
		JsonArray row = new JsonArray();
		row.add(button);
		JsonArray rows = new JsonArray();
		rows.add(row);
		JsonObject markup = new JsonObject();
		markup.add("inline_keyboard", rows);
		return markup;
	}

	private final TelegramApi api;
	private final long chatId;
	private final Path stateFile;
	private final String pack;
	private final String address;
	private final String panelUrl;
	private final LiveServer live;
	private final ScheduledExecutorService scheduler;
	private volatile ServerState state = ServerState.starting();
	private Integer messageId;
	private String shown;
	private final Object lock = new Object();

	public StatusBoard(TelegramApi api, long chatId, Path serverDir, String pack, String address, String panelUrl,
			LiveServer live) {
		this.api = api;
		this.chatId = chatId;
		this.stateFile = serverDir.resolve(STATE_FILE);
		this.pack = pack == null ? "" : pack;
		this.address = address == null ? "" : address;
		this.panelUrl = panelUrl == null ? "" : panelUrl;
		this.live = live;
		this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
			Thread t = new Thread(r, "modpack-bridge-status");
			t.setDaemon(true);
			return t;
		});
	}

	/** Блокирующий: публикует «запускается» и запускает периодическую сверку. Вызывать не из серверного потока. */
	public void start() {
		messageId = load();
		publish();
		scheduler.scheduleWithFixedDelay(() -> {
			try {
				refresh();
			} catch (RuntimeException e) {
				LOG.warn("статус: сверка не удалась: {}", e.toString());
			}
		}, firstRefreshSeconds, refreshSeconds, TimeUnit.SECONDS);
	}

	/** Блокирующий; offline — показать «выключен». */
	public void stop(boolean offline) {
		scheduler.shutdownNow();
		if (offline) {
			state = ServerState.offline();
			publish();
		}
	}

	/** Событие сервера (любой поток): всё делается в фоне. */
	public void onEvent(String kind) {
		switch (kind) {
			case "server_started" -> scheduler.execute(() -> {
				state = new ServerState(Phase.ONLINE, state.players(), state.maxPlayers());
				refresh();
			});
			case "server_stopping" -> scheduler.execute(() -> {
				state = ServerState.offline();
				publish();
			});
			case "join", "leave" -> scheduler.schedule(this::refresh, eventDelayMillis, TimeUnit.MILLISECONDS);
			default -> {
			}
		}
	}

	/** Список игроков с сервера. Пока сервер не запустился — остаёмся в «запускается». */
	public void refresh() {
		if (live == null || !live.connected() || state.phase() == Phase.OFFLINE) {
			return;
		}
		List<String> players;
		int max;
		try {
			players = live.online();
			max = live.maxPlayers();
		} catch (RuntimeException e) {
			return;
		}
		state = new ServerState(Phase.ONLINE, players, max);
		publish();
	}

	private void publish() {
		String text = render(state, pack, address);
		synchronized (lock) {
			if (text.equals(shown)) {
				return;
			}
			try {
				if (messageId != null && edit(text)) {
					shown = text;
					return;
				}
				post(text);
				shown = text;
			} catch (IOException e) {
				LOG.error("статус: не удалось обновить закреплённое сообщение: {}", TelegramApi.describe(e));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
	}

	/** false — сообщения больше нет (удалили), надо отправить новое. */
	private boolean edit(String text) throws IOException, InterruptedException {
		try {
			api.editMessageText(chatId, messageId, text, keyboard(panelUrl));
		} catch (TelegramApi.ApiException e) {
			if (e.isBadRequest()) {
				String d = e.description.toLowerCase(Locale.ROOT);
				if (d.contains("not modified")) {
					return true;
				}
				if (d.contains("not found") || d.contains("can't be edited")) {
					return false;
				}
			}
			throw e;
		}
		return true;
	}

	private void post(String text) throws IOException, InterruptedException {
		JsonObject message = api.sendMessage(chatId, text, "HTML", null, true, keyboard(panelUrl));
		messageId = message.get("message_id").getAsInt();
		save();
		try {
			api.pinChatMessage(chatId, messageId);
		} catch (TelegramApi.ApiException e) {
			LOG.warn("статус: не удалось закрепить (нужны права админа «закреплять сообщения»): {}", e.description);
		}
	}

	private Integer load() {
		try {
			JsonObject data = JsonParser.parseString(Files.readString(stateFile, StandardCharsets.UTF_8)).getAsJsonObject();
			if (!data.has("chat_id") || data.get("chat_id").getAsLong() != chatId || !data.has("message_id")) {
				return null;
			}
			return data.get("message_id").getAsInt();
		} catch (IOException | RuntimeException e) {
			return null;
		}
	}

	private void save() {
		try {
			Files.createDirectories(stateFile.getParent());
			JsonObject data = new JsonObject();
			data.addProperty("chat_id", chatId);
			data.addProperty("message_id", messageId);
			Files.writeString(stateFile, data.toString(), StandardCharsets.UTF_8);
		} catch (IOException e) {
			LOG.error("статус: не удалось сохранить id сообщения: {}", e.toString());
		}
	}
}
