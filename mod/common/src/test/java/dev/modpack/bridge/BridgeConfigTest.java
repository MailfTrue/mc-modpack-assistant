package dev.modpack.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BridgeConfigTest {
	@Test
	void createsConfigWithDefaults(@TempDir Path dir) throws Exception {
		Path path = dir.resolve("config/modpack-bridge.json");
		BridgeConfig config = BridgeConfig.loadOrCreate(path);
		assertEquals("claude-opus-5-5", config.llm.model);
		assertEquals("anthropic", config.llm.provider);
		assertEquals(50, config.llm.questionsPerUserPerDay);
		String text = Files.readString(path);
		assertTrue(text.contains("\"apiKey\": \"\""));
		assertTrue(text.contains("\"allowedChatIds\""));
		assertFalse(text.contains("\"url\""), "старые поля WebSocket-моста не создаются");
	}

	@Test
	void keepsUserValuesAndFillsMissingFields(@TempDir Path dir) throws Exception {
		Path path = dir.resolve("modpack-bridge.json");
		Files.writeString(path, "{\"llm\": {\"apiKey\": \"sk-test\", \"model\": \"sonnet\"}, \"events\": {\"chat\": false}}",
				StandardCharsets.UTF_8);
		BridgeConfig config = BridgeConfig.loadOrCreate(path);
		assertEquals("sk-test", config.llm.apiKey);
		assertEquals("sonnet", config.llm.model);
		assertEquals(30, config.llm.maxTurns);
		assertFalse(config.events.chat);
		assertTrue(config.events.death);
		assertTrue(Files.readString(path).contains("joinLeave"));
		assertTrue(Files.readString(path).contains("\"effort\""));
	}

	@Test
	void dropsObsoleteBridgeFieldsOnRewrite(@TempDir Path dir) throws Exception {
		Path path = dir.resolve("modpack-bridge.json");
		Files.writeString(path, "{\"url\": \"ws://127.0.0.1:9000\", \"token\": \"t\", \"brain\": {\"autostart\": true},"
				+ " \"telegram\": {\"token\": \"123:tg\", \"allowedChatIds\": [-100123, 42]}}", StandardCharsets.UTF_8);
		BridgeConfig config = BridgeConfig.loadOrCreate(path);
		assertEquals("123:tg", config.telegram.token);
		assertEquals(List.of(-100123L, 42L), config.telegram.allowedChatIds);
		assertEquals(-100123L, config.telegram.eventsChat());
		String text = Files.readString(path);
		assertFalse(text.contains("ws://"));
		assertFalse(text.contains("autostart"));
	}

	@Test
	void keepsStatusSectionOfOlderTelegramConfig(@TempDir Path dir) throws Exception {
		Path path = dir.resolve("modpack-bridge.json");
		Files.writeString(path, "{\"telegram\": {\"token\": \"x\"}}", StandardCharsets.UTF_8);
		BridgeConfig loaded = BridgeConfig.loadOrCreate(path);
		assertTrue(loaded.telegram.status.pinned);
		assertNull(loaded.telegram.eventsChat());
		Files.writeString(path, "{\"telegram\": {\"status\": {\"panelUrl\": \"https://example.com\", \"pinned\": false}}}",
				StandardCharsets.UTF_8);
		BridgeConfig config = BridgeConfig.loadOrCreate(path);
		assertEquals("https://example.com", config.telegram.status.panelUrl);
		assertFalse(config.telegram.status.pinned);
		assertTrue(Files.readString(path).contains("\"address\""));
	}

	@Test
	void apiKeyFallsBackToEnvironment(@TempDir Path dir) throws Exception {
		BridgeConfig config = BridgeConfig.loadOrCreate(dir.resolve("modpack-bridge.json"));
		String env = System.getenv("ANTHROPIC_API_KEY");
		if (env == null || env.isBlank()) {
			assertNull(config.llm.resolveApiKey());
		} else {
			assertEquals(env.strip(), config.llm.resolveApiKey());
		}
		config.llm.apiKey = " sk-from-config ";
		assertEquals("sk-from-config", config.llm.resolveApiKey());
	}

	@Test
	void discordSectionCreatedAndFilled(@TempDir Path dir) throws Exception {
		Path path = dir.resolve("modpack-bridge.json");
		BridgeConfig fresh = BridgeConfig.loadOrCreate(path);
		assertFalse(fresh.discord.enabled());
		String text = Files.readString(path);
		assertTrue(text.contains("\"discord\""));
		assertTrue(text.contains("\"channels\""));
		assertTrue(text.contains("\"ai\": \"\""));
		Files.writeString(path, "{\"discord\": {\"token\": \"t.o.ken\", \"channels\": {\"events\": \"123\"}}}", StandardCharsets.UTF_8);
		BridgeConfig config = BridgeConfig.loadOrCreate(path);
		assertTrue(config.discord.enabled());
		assertEquals("123", config.discord.channels.events);
		assertEquals("", config.discord.channels.chat);
		assertTrue(config.discord.status.pinned);
		assertTrue(Files.readString(path).contains("\"status\": \"\""), "пустые каналы дописываются в файл");
		assertTrue(config.events.allows("join"));
		config.events.joinLeave = false;
		assertFalse(config.events.allows("leave"));
		assertFalse(config.events.allows("whatever"));
	}
}
