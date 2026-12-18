package dev.modpack.bridge.notify;

/**
 * Канал уведомлений сервера — бот одного мессенджера (Telegram, Discord). Все методы вызываются из любого потока
 * и не должны блокировать серверный поток дольше, чем нужно (исключение — {@link #stop}, он ждёт завершения).
 * События фильтрует и раздаёт {@link Notifiers}: сюда каждое приходит ровно один раз.
 */
public interface Notifier {
	/** Для логов: «Telegram», «Discord». */
	String name();

	/** Сервер запускается: поднять соединения, опубликовать «запускается». */
	void start();

	/** Сервер остановлен: показать «выключен», закрыть соединения. Блокирующий, но ограниченный по времени. */
	void stop();

	/**
	 * Событие сервера.
	 *
	 * @param announce false — событие выключено в config.events: не публиковать, но учесть для статуса сервера
	 */
	void onEvent(ServerEvent event, boolean announce);

	/** Копия вопроса /ai из игры и ответа на него; ответ на неё в мессенджере продолжает этот разговор. */
	void mirrorGameQuestion(String player, String question, String answer, String sessionId);
}
