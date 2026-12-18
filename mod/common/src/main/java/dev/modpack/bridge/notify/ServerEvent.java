package dev.modpack.bridge.notify;

/**
 * Событие сервера для каналов уведомлений (Telegram, Discord): без разметки, только данные.
 * Текст под конкретный мессенджер делает {@link EventText}.
 *
 * @param kind        server_started | server_stopping | join | leave | death | advancement | chat
 * @param player      ник игрока (для событий без игрока — null)
 * @param message     сообщение смерти или текст чата
 * @param title       название достижения
 * @param description описание достижения
 * @param frame       рамка достижения: task | goal | challenge
 */
public record ServerEvent(String kind, String player, String message, String title, String description, String frame) {
	public static ServerEvent of(String kind) {
		return new ServerEvent(kind, null, null, null, null, null);
	}

	public static ServerEvent player(String kind, String player) {
		return new ServerEvent(kind, player, null, null, null, null);
	}

	public static ServerEvent death(String player, String message) {
		return new ServerEvent("death", player, message, null, null, null);
	}

	public static ServerEvent chat(String player, String message) {
		return new ServerEvent("chat", player, message, null, null, null);
	}

	public static ServerEvent advancement(String player, String title, String description, String frame) {
		return new ServerEvent("advancement", player, null, title, description, frame);
	}

	/** Сообщение игрового чата (идёт в канал чата, а не событий). */
	public boolean isChat() {
		return "chat".equals(kind);
	}
}
