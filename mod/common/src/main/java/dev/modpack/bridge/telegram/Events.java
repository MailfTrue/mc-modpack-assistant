package dev.modpack.bridge.telegram;

import java.util.Map;

/** События сервера → текст для Telegram (HTML). */
public final class Events {
	private static final Map<String, String> FRAMES = Map.of("task", "🏅", "goal", "🎯", "challenge", "🏆");

	public record Event(String kind, String player, String message, String title, String description, String frame) {
		public static Event of(String kind) {
			return new Event(kind, null, null, null, null, null);
		}

		public static Event player(String kind, String player) {
			return new Event(kind, player, null, null, null, null);
		}

		public static Event death(String player, String message) {
			return new Event("death", player, message, null, null, null);
		}

		public static Event chat(String player, String message) {
			return new Event("chat", player, message, null, null, null);
		}

		public static Event advancement(String player, String title, String description, String frame) {
			return new Event("advancement", player, null, title, description, frame);
		}
	}

	private Events() {
	}

	/** null — событие не публикуем (неизвестное или пустое). */
	public static String format(Event event) {
		String name = event.player() == null ? "?" : event.player();
		String player = "<b>" + TelegramFormat.escape(name) + "</b>";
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
				return "💀 " + TelegramFormat.escape(message);
			}
			case "advancement": {
				String icon = FRAMES.getOrDefault(event.frame() == null ? "" : event.frame(), "🏅");
				String title = TelegramFormat.escape(event.title() == null ? "?" : event.title());
				String text = icon + " " + player + " получил достижение <b>[" + title + "]</b>";
				if (event.description() != null && !event.description().isEmpty()) {
					text += "\n<i>" + TelegramFormat.escape(event.description()) + "</i>";
				}
				return text;
			}
			case "chat": {
				String message = event.message() == null ? "" : event.message().strip();
				return message.isEmpty() ? null : "💬 " + player + ": " + TelegramFormat.escape(message);
			}
			default:
				return null;
		}
	}
}
