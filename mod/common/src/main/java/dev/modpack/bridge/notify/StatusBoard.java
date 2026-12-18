package dev.modpack.bridge.notify;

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

/**
 * Сообщение со статусом сервера: одно на канал, бот его редактирует, а не пишет заново.
 * Логика (фазы, сверка с сервером, память об id сообщения) общая; отправку, правку и разметку
 * даёт {@link Target} конкретного мессенджера.
 */
public final class StatusBoard {
	private static final Logger LOG = LoggerFactory.getLogger("modpack-bridge/status");
	/** Сверка со списком игроков на сервере — на случай пропущенных событий. */
	public static long refreshSeconds = 5 * 60;
	public static long firstRefreshSeconds = 15;
	/** Вход/выход: игрок попадает в список (и пропадает из него) чуть позже события. */
	public static long eventDelayMillis = 2000;

	public enum Phase { STARTING, ONLINE, OFFLINE }

	public record ServerState(Phase phase, List<String> players, Integer maxPlayers) {
		public static ServerState starting() {
			return new ServerState(Phase.STARTING, List.of(), null);
		}

		public static ServerState offline() {
			return new ServerState(Phase.OFFLINE, List.of(), null);
		}
	}

	/** Мессенджер: что умеет делать с сообщением статуса. */
	public interface Target {
		/** Текст статуса в разметке мессенджера. */
		String render(ServerState state);

		/** Отправить новое сообщение (и закрепить, если нужно); вернуть его id. */
		String post(String text) throws IOException, InterruptedException;

		/** Заменить текст сообщения; false — сообщения больше нет (удалили), надо отправить новое. */
		boolean edit(String messageId, String text) throws IOException, InterruptedException;

		/** Описание ошибки для лога без секретов. */
		String describe(Exception e);
	}

	public static String render(ServerState state, String pack, String address, Markup m) {
		List<String> lines = new ArrayList<>();
		if (state.phase() == Phase.ONLINE) {
			lines.add("🟢 " + m.bold("Сервер онлайн"));
			String count = state.maxPlayers() != null && state.maxPlayers() > 0
					? state.players().size() + "/" + state.maxPlayers() : String.valueOf(state.players().size());
			List<String> sorted = new ArrayList<>(state.players());
			sorted.sort(Comparator.comparing(s -> s.toLowerCase(Locale.ROOT)));
			List<String> names = new ArrayList<>();
			for (String p : sorted) {
				names.add(m.escape(p));
			}
			lines.add("👥 Игроки " + count + (names.isEmpty() ? " — никого" : ": " + String.join(", ", names)));
		} else if (state.phase() == Phase.STARTING) {
			lines.add("🟡 " + m.bold("Сервер запускается…"));
		} else {
			lines.add("🔴 " + m.bold("Сервер выключен"));
		}
		if (address != null && !address.isEmpty()) {
			lines.add("🌐 Адрес: " + m.code(m.escape(address)));
		}
		if (pack != null && !pack.isEmpty()) {
			lines.add("🧩 " + m.escape(pack));
		}
		return String.join("\n", lines);
	}

	private final Target target;
	private final String channelKey;
	private final Path stateFile;
	private final LiveServer live;
	private final ScheduledExecutorService scheduler;
	private volatile ServerState state = ServerState.starting();
	private String messageId;
	private String shown;
	private final Object lock = new Object();

	/**
	 * @param channelKey id чата/канала — сохраняется рядом с id сообщения, чтобы не править сообщение в другом канале
	 * @param stateFile  файл с id сообщения: он переживает перезапуски, иначе каждый старт плодил бы новое сообщение
	 */
	public StatusBoard(Target target, String channelKey, Path stateFile, LiveServer live) {
		this.target = target;
		this.channelKey = channelKey;
		this.stateFile = stateFile;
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
		if (scheduler.isShutdown()) {
			return;
		}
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
		String text = target.render(state);
		synchronized (lock) {
			if (text.equals(shown)) {
				return;
			}
			try {
				if (messageId != null && target.edit(messageId, text)) {
					shown = text;
					return;
				}
				messageId = target.post(text);
				save();
				shown = text;
			} catch (IOException e) {
				LOG.error("статус: не удалось обновить сообщение: {}", target.describe(e));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
	}

	private String load() {
		try {
			JsonObject data = JsonParser.parseString(Files.readString(stateFile, StandardCharsets.UTF_8)).getAsJsonObject();
			if (!data.has("chat_id") || !data.get("chat_id").getAsString().equals(channelKey) || !data.has("message_id")) {
				return null;
			}
			return data.get("message_id").getAsString();
		} catch (IOException | RuntimeException e) {
			return null;
		}
	}

	private void save() {
		try {
			Files.createDirectories(stateFile.getParent());
			JsonObject data = new JsonObject();
			data.addProperty("chat_id", channelKey);
			data.addProperty("message_id", messageId);
			Files.writeString(stateFile, data.toString(), StandardCharsets.UTF_8);
		} catch (IOException e) {
			LOG.error("статус: не удалось сохранить id сообщения: {}", e.toString());
		}
	}
}
