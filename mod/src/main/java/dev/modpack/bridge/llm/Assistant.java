package dev.modpack.bridge.llm;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Помощник: очередь вопросов к {@link LlmProvider} вне серверного потока, ограничение параллельности,
 * общий таймаут, понятные тексты ошибок и логи стоимости. Набор инструментов задаётся при создании.
 */
public final class Assistant implements AutoCloseable {
	private static final Logger LOG = LoggerFactory.getLogger("modpack-bridge/llm");

	public static final String TIMEOUT_TEXT = "Не успел ответить за отведённое время, попробуй спросить попроще.";
	public static final String ERROR_TEXT = "Что-то сломалось при обращении к ИИ, загляни в логи.";

	private final LlmProvider provider;
	private final List<LlmTool> tools;
	private final Duration timeout;
	private final Semaphore slots;
	private final ExecutorService executor;

	public Assistant(LlmProvider provider, List<LlmTool> tools, Duration timeout, int maxParallel) {
		this.provider = provider;
		this.tools = List.copyOf(tools);
		this.timeout = timeout;
		int parallel = Math.max(1, maxParallel);
		this.slots = new Semaphore(parallel);
		this.executor = Executors.newFixedThreadPool(parallel + 2, r -> {
			Thread t = new Thread(r, "modpack-bridge-llm");
			t.setDaemon(true);
			return t;
		});
	}

	public String model() {
		return provider.model();
	}

	/** Блокирующий вызов; делать из рабочего потока. */
	public LlmAnswer ask(String question, String systemPrompt, List<LlmImage> images, String sessionId) {
		LlmRequest request = new LlmRequest(systemPrompt, question, images, sessionId, tools, timeout);
		long started = System.currentTimeMillis();
		try {
			slots.acquire();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return LlmAnswer.failed(ERROR_TEXT, sessionId);
		}
		try {
			LlmAnswer answer = provider.ask(request);
			LOG.info("LLM: {}, ходов {}, {} с, ${}, токены in {} / cache {}+{} / out {}, инструменты: {}",
					answer.ok() ? "ok" : "fail", answer.turns(), (System.currentTimeMillis() - started) / 1000,
					String.format(Locale.ROOT, "%.4f", answer.costUsd()), answer.usage().input(),
					answer.usage().cacheWrite(), answer.usage().cacheRead(), answer.usage().output(), answer.toolsUsed());
			return answer;
		} catch (TimeoutException e) {
			LOG.warn("LLM: таймаут {} с", timeout.toSeconds());
			return LlmAnswer.failed(TIMEOUT_TEXT, sessionId);
		} catch (Exception e) {
			LOG.error("LLM: ошибка запроса: {}", AnthropicProvider.describe(e));
			LOG.debug("LLM: стек", e);
			return LlmAnswer.failed(ERROR_TEXT, sessionId);
		} finally {
			slots.release();
		}
	}

	/** Асинхронно: ответ придёт в callback в рабочем потоке (вызывающий сам переносит его в серверный поток). */
	public void askAsync(String question, String systemPrompt, List<LlmImage> images, String sessionId,
			Consumer<LlmAnswer> callback) {
		executor.execute(() -> {
			LlmAnswer answer;
			try {
				answer = ask(question, systemPrompt, images, sessionId);
			} catch (RuntimeException e) {
				LOG.error("LLM: необработанная ошибка", e);
				answer = LlmAnswer.failed(ERROR_TEXT, sessionId);
			}
			try {
				callback.accept(answer);
			} catch (RuntimeException e) {
				LOG.error("LLM: ошибка при доставке ответа", e);
			}
		});
	}

	public ExecutorService executor() {
		return executor;
	}

	@Override
	public void close() {
		executor.shutdownNow();
		try {
			executor.awaitTermination(2, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		provider.close();
	}
}
