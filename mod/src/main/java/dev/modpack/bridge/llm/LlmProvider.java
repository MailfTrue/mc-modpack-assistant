package dev.modpack.bridge.llm;

/**
 * Бэкенд LLM. Единственная точка, где знают про конкретный API (Anthropic, OpenAI-совместимый, …).
 * Провайдер сам ведёт историю разговоров по sessionId: формат сообщений у каждого API свой.
 * Вызовы блокирующие и потокобезопасные; вызывать не из серверного потока.
 */
public interface LlmProvider extends AutoCloseable {
	/** Имя модели для логов и оценки стоимости. */
	String model();

	/**
	 * Задать вопрос и прогнать цикл инструментов до финального ответа.
	 * Исключение — только при сбое самого API (сеть, ключ, лимиты); отказ модели или лимит ходов — в {@link LlmAnswer#ok()}.
	 */
	LlmAnswer ask(LlmRequest request) throws Exception;

	@Override
	void close();
}
