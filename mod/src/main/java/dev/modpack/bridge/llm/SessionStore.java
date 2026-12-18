package dev.modpack.bridge.llm;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Разговоры в памяти: последние {@code capacity}, не старше {@code ttlMillis}.
 * Переживать перезапуск сервера они не обязаны: бот тогда просто начнёт разговор заново.
 */
public final class SessionStore<T> {
	private record Entry<T>(T value, long touchedAt) {
	}

	private final int capacity;
	private final long ttlMillis;
	private final LinkedHashMap<String, Entry<T>> entries = new LinkedHashMap<>(64, 0.75f, true);

	public SessionStore(int capacity, long ttlMillis) {
		this.capacity = capacity;
		this.ttlMillis = ttlMillis;
	}

	public static String newId() {
		return UUID.randomUUID().toString();
	}

	public synchronized T get(String id) {
		if (id == null) {
			return null;
		}
		Entry<T> entry = entries.get(id);
		if (entry == null) {
			return null;
		}
		if (System.currentTimeMillis() - entry.touchedAt() > ttlMillis) {
			entries.remove(id);
			return null;
		}
		return entry.value();
	}

	public synchronized void put(String id, T value) {
		entries.put(id, new Entry<>(value, System.currentTimeMillis()));
		while (entries.size() > capacity) {
			String eldest = entries.keySet().iterator().next();
			entries.remove(eldest);
		}
	}

	public synchronized int size() {
		return entries.size();
	}
}
