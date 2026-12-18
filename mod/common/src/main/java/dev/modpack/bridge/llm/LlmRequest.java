package dev.modpack.bridge.llm;

import java.time.Duration;
import java.util.List;

/**
 * Один вопрос к модели.
 *
 * @param systemPrompt системный промпт (стабильный текст — кэшируется провайдером)
 * @param text         текст вопроса (уже с контекстом игрока и т. п.)
 * @param images       картинки к вопросу
 * @param sessionId    продолжить разговор с этим id; null или неизвестный id — новый разговор
 * @param tools        инструменты, доступные модели
 * @param timeout      сколько всего можно думать (вместе со всеми вызовами инструментов)
 */
public record LlmRequest(
		String systemPrompt,
		String text,
		List<LlmImage> images,
		String sessionId,
		List<LlmTool> tools,
		Duration timeout) {
	public LlmRequest {
		images = images == null ? List.of() : List.copyOf(images);
		tools = tools == null ? List.of() : List.copyOf(tools);
	}
}
