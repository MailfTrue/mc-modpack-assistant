package dev.modpack.bridge.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class LlmCoreTest {
	@Test
	void dailyLimitResetsNextDay() {
		Instant[] now = {Instant.parse("2026-12-17T10:00:00Z")};
		Clock clock = new Clock() {
			@Override
			public ZoneOffset getZone() {
				return ZoneOffset.UTC;
			}

			@Override
			public Clock withZone(java.time.ZoneId zone) {
				return this;
			}

			@Override
			public Instant instant() {
				return now[0];
			}
		};
		DailyLimit limit = new DailyLimit(2, clock);
		assertTrue(limit.tryAcquire("u1"));
		assertTrue(limit.tryAcquire("u1"));
		assertFalse(limit.tryAcquire("u1"));
		assertTrue(limit.tryAcquire("u2"));
		now[0] = Instant.parse("2026-12-18T00:00:01Z");
		assertTrue(limit.tryAcquire("u1"));
	}

	@Test
	void sessionStoreEvictsAndExpires() throws Exception {
		SessionStore<String> store = new SessionStore<>(2, 50);
		store.put("a", "1");
		store.put("b", "2");
		store.put("c", "3");
		assertNull(store.get("a"));
		assertEquals("3", store.get("c"));
		Thread.sleep(80);
		assertNull(store.get("c"));
	}

	@Test
	void modelAliasesAndPricing() {
		assertEquals("claude-opus-5-5", AnthropicProvider.resolveModel("opus"));
		assertEquals("claude-opus-5-5", AnthropicProvider.resolveModel(""));
		assertEquals("claude-sonnet-5-5", AnthropicProvider.resolveModel("sonnet"));
		assertEquals("claude-haiku-5-5", AnthropicProvider.resolveModel("haiku"));
		assertEquals("claude-opus-4-8", AnthropicProvider.resolveModel("claude-opus-4-8"));
		assertTrue(AnthropicProvider.supportsFallbacks("claude-opus-5-5"));
		assertFalse(AnthropicProvider.supportsFallbacks("claude-haiku-5-5"));
		// 1 млн входных + 100 тыс. выходных на Opus 5.5: $4 + $2 = $6, плюс 2 поиска по $0.01.
		double cost = ModelPricing.estimate("claude-opus-5-5", new LlmAnswer.Usage(1_000_000, 0, 0, 100_000, 2));
		assertEquals(6.02, cost, 1e-9);
		assertEquals(0.0001, ModelPricing.estimate("claude-haiku-5-5", new LlmAnswer.Usage(1_000_000, 0, 0, 0, 0)) - 0.0999, 1e-9);
	}

	@Test
	void promptsMentionPackAndTools() {
		PackInfo pack = new PackInfo("TestPack", "хардкор", "1.20.1", "Fabric", 120, true);
		assertEquals("со сборкой TestPack (Fabric 1.20.1, около 120 модов). О сборке: хардкор", pack.describe());
		assertEquals("версию 1.20.1 Fabric", pack.versionHint());
		Prompts prompts = new Prompts(pack);
		assertTrue(prompts.game().contains("find_item"));
		assertTrue(prompts.game().contains("[[minecraft:diamond]]"));
		assertTrue(prompts.telegram().contains("Telegram-группе"));
		assertTrue(prompts.telegram().contains("Квесты переведены на русский"));
		assertTrue(new Prompts(PackInfo.empty()).game().contains("с модами"));
		assertEquals("версию игры на сервере", PackInfo.empty().versionHint());
	}

	@Test
	void toolSchemaBuilder() {
		var schema = LlmTool.Schema.object().string("query", "что").integer("limit", "сколько", 1, 20)
				.enumeration("mode", "режим", "a", "b").required("query").build();
		assertEquals("object", schema.get("type").getAsString());
		assertEquals("string", schema.getAsJsonObject("properties").getAsJsonObject("query").get("type").getAsString());
		assertEquals(20, schema.getAsJsonObject("properties").getAsJsonObject("limit").get("maximum").getAsInt());
		assertEquals(2, schema.getAsJsonObject("properties").getAsJsonObject("mode").getAsJsonArray("enum").size());
		assertEquals("query", schema.getAsJsonArray("required").get(0).getAsString());
	}
}
