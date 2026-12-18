package dev.modpack.bridge.llm;

import java.time.Clock;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;

/** Лимит вопросов на человека в день (ключ — uuid игрока или id пользователя Telegram). */
public final class DailyLimit {
	private final int perDay;
	private final Clock clock;
	private LocalDate day;
	private final Map<String, Integer> usage = new HashMap<>();

	public DailyLimit(int perDay) {
		this(perDay, Clock.systemDefaultZone());
	}

	public DailyLimit(int perDay, Clock clock) {
		this.perDay = perDay;
		this.clock = clock;
	}

	public int perDay() {
		return perDay;
	}

	/** true — вопрос разрешён и засчитан; false — лимит на сегодня исчерпан. */
	public synchronized boolean tryAcquire(String key) {
		LocalDate today = LocalDate.now(clock);
		if (!today.equals(day)) {
			day = today;
			usage.clear();
		}
		int used = usage.getOrDefault(key, 0);
		if (used >= perDay) {
			return false;
		}
		usage.put(key, used + 1);
		return true;
	}
}
