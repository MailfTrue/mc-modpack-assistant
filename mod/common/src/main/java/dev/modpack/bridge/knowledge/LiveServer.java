package dev.modpack.bridge.knowledge;

import com.google.gson.JsonObject;

import java.util.List;

/**
 * Живые данные с работающего сервера для инструментов модели. Реализация выполняет работу в серверном
 * потоке и возвращает результат в вызывающий (рабочий) поток; все методы блокирующие.
 */
public interface LiveServer {
	final class LiveException extends Exception {
		public LiveException(String message) {
			super(message);
		}
	}

	/** Сервер запущен и принимает запросы. */
	boolean connected();

	List<String> online();

	/** Максимум игроков на сервере (0 — неизвестно). */
	int maxPlayers();

	JsonObject inventory(String player) throws LiveException;

	JsonObject meStorage(String player) throws LiveException;

	JsonObject nearbyContainers(String player) throws LiveException;

	/** Подсветить блоки ("x y z") для игрока; возвращает, сколько подсвечено. */
	int highlight(String player, List<String> positions) throws LiveException;
}
