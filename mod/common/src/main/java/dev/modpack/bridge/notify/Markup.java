package dev.modpack.bridge.notify;

/**
 * Разметка мессенджера для общих текстов (события, статус): Telegram — HTML, Discord — markdown.
 * Всё, что приходит из игры (ники, сообщения), пропускается через {@link #escape}.
 */
public interface Markup {
	String escape(String text);

	String bold(String escaped);

	String italic(String escaped);

	String code(String escaped);
}
