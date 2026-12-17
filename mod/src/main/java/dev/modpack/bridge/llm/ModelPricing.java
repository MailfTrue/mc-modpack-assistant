package dev.modpack.bridge.llm;

import java.util.Locale;

/**
 * Цены Claude API (долларов за миллион токенов) для оценки стоимости ответа в логах.
 * Значения на 2026-12; для неизвестной модели берутся цены Opus.
 */
public final class ModelPricing {
	/** Веб-поиск оплачивается отдельно: $10 за 1000 запросов. */
	private static final double WEB_SEARCH_USD = 10.0 / 1000;

	public record Prices(double input, double cacheWrite, double cacheRead, double output) {
	}

	private ModelPricing() {
	}

	public static Prices of(String model) {
		String m = model == null ? "" : model.toLowerCase(Locale.ROOT);
		if (m.contains("haiku-5")) {
			return new Prices(0.10, 0.125, 0.01, 0.50);
		}
		if (m.contains("haiku")) {
			return new Prices(1.0, 1.25, 0.10, 5.0);
		}
		if (m.contains("sonnet-5-5")) {
			return new Prices(2.0, 2.5, 0.10, 10.0);
		}
		if (m.contains("sonnet-5")) {
			return new Prices(2.0, 2.5, 0.20, 10.0);
		}
		if (m.contains("sonnet")) {
			return new Prices(3.0, 3.75, 0.30, 15.0);
		}
		if (m.contains("opus-5-5")) {
			return new Prices(4.0, 5.0, 0.20, 20.0);
		}
		if (m.contains("opus")) {
			return new Prices(5.0, 6.25, 0.50, 25.0);
		}
		if (m.contains("fable-5-2") || m.contains("mythos-5-2")) {
			return new Prices(8.0, 10.0, 0.20, 40.0);
		}
		if (m.contains("fable") || m.contains("mythos")) {
			return new Prices(10.0, 12.5, 1.0, 50.0);
		}
		return new Prices(4.0, 5.0, 0.20, 20.0);
	}

	public static double estimate(String model, LlmAnswer.Usage usage) {
		Prices p = of(model);
		double tokens = usage.input() * p.input() + usage.cacheWrite() * p.cacheWrite()
				+ usage.cacheRead() * p.cacheRead() + usage.output() * p.output();
		return tokens / 1_000_000 + usage.webSearches() * WEB_SEARCH_USD;
	}
}
