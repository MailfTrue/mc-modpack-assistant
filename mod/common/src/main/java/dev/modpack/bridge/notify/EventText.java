package dev.modpack.bridge.notify;

import java.util.Map;

/** Событие сервера → текст уведомления в разметке мессенджера. Одна логика на все каналы. */
public final class EventText {
	private static final Map<String, String> FRAMES = Map.of("task", "🏅", "goal", "🎯", "challenge", "🏆");

	private EventText() {
	}

	/** null — событие не публикуем (неизвестное или пустое). */
	public static String format(ServerEvent event, Markup m) {
		String name = event.player() == null ? "?" : event.player();
		String player = m.bold(m.escape(name));
		switch (event.kind()) {
			case "server_started":
				return "🟢 Сервер запущен";
			case "server_stopping":
				return "🔴 Сервер останавливается";
			case "join":
				return "➕ " + player + " зашёл на сервер";
			case "leave":
				return "➖ " + player + " вышел с сервера";
			case "death": {
				String message = event.message() == null || event.message().isEmpty() ? name + " умер" : event.message();
				return "💀 " + m.escape(message);
			}
			case "advancement": {
				String icon = FRAMES.getOrDefault(event.frame() == null ? "" : event.frame(), "🏅");
				String title = m.escape(event.title() == null ? "?" : event.title());
				String text = icon + " " + player + " получил достижение " + m.bold("[" + title + "]");
				if (event.description() != null && !event.description().isEmpty()) {
					text += "\n" + m.italic(m.escape(event.description()));
				}
				return text;
			}
			case "chat": {
				String message = event.message() == null ? "" : event.message().strip();
				return message.isEmpty() ? null : "💬 " + player + ": " + m.escape(message);
			}
			default:
				return null;
		}
	}
}
