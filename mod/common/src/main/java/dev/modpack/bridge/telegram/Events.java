package dev.modpack.bridge.telegram;

import dev.modpack.bridge.notify.EventText;
import dev.modpack.bridge.notify.ServerEvent;

/** События сервера → текст для Telegram (HTML). Логика общая с другими каналами, см. {@link EventText}. */
public final class Events {
	private Events() {
	}

	/** null — событие не публикуем (неизвестное или пустое). */
	public static String format(ServerEvent event) {
		return EventText.format(event, TelegramFormat.MARKUP);
	}
}
