package dev.modpack.bridge.llm;

import java.util.List;

/**
 * Ответ модели.
 *
 * @param text      текст для пользователя (при ошибке — понятное объяснение)
 * @param sessionId id разговора, чтобы продолжить его следующим вопросом (null — продолжать нечего)
 * @param ok        false — ответ не получен (ошибка, таймаут, лимит ходов)
 * @param turns     сколько запросов к API ушло
 * @param toolsUsed имена вызванных инструментов по порядку
 * @param usage     токены за весь ответ
 * @param costUsd   оценка стоимости по ценам API
 */
public record LlmAnswer(
		String text, String sessionId, boolean ok, int turns, List<String> toolsUsed, Usage usage, double costUsd) {

	public record Usage(long input, long cacheWrite, long cacheRead, long output, long webSearches) {
		public static final Usage ZERO = new Usage(0, 0, 0, 0, 0);

		public Usage plus(Usage other) {
			return new Usage(input + other.input, cacheWrite + other.cacheWrite, cacheRead + other.cacheRead,
					output + other.output, webSearches + other.webSearches);
		}
	}

	public LlmAnswer {
		toolsUsed = toolsUsed == null ? List.of() : List.copyOf(toolsUsed);
		usage = usage == null ? Usage.ZERO : usage;
	}

	public static LlmAnswer failed(String text, String sessionId) {
		return new LlmAnswer(text, sessionId, false, 0, List.of(), Usage.ZERO, 0);
	}
}
