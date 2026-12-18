package dev.modpack.bridge.llm;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileAccessTest {
	@TempDir
	Path server;
	FileAccess access;
	FileTools tools;

	@BeforeEach
	void setUp() throws Exception {
		Files.createDirectories(server.resolve("config/ftbquests"));
		Files.writeString(server.resolve("config/ftbquests/a.snbt"), "netherite: 1\nother: 2\n", StandardCharsets.UTF_8);
		Files.writeString(server.resolve("server.properties"), "rcon.password=secret\n", StandardCharsets.UTF_8);
		Files.writeString(server.resolve("config/modpack-bridge.json"), "{\"apiKey\": \"sk-secret\"}", StandardCharsets.UTF_8);
		Files.createDirectories(server.resolve("modpack-bridge/export"));
		Files.writeString(server.resolve("modpack-bridge/export/recipes.json"), "[]", StandardCharsets.UTF_8);
		access = new FileAccess(server);
		tools = new FileTools(access);
	}

	@Test
	void allowed() {
		assertNull(access.check("config/ftbquests/quests/chapters/main_story.snbt"));
		assertNull(access.check("config"));
		assertNull(access.check("."));
		assertNull(access.checkPattern("mods/*.jar"));
		assertNull(access.check(server.resolve("config").resolve("a.json").toString()));
	}

	@Test
	void denied() {
		for (String path : List.of("../secret.txt", "C:/Users/1/.claude/.credentials.json", "/etc/passwd",
				"server.properties", "config/modpack-bridge.json", "config/../server.properties", "brain/.env",
				"modpack-bridge/export/recipes.json", "modpack-bridge", "modpack-bridge/status-message-discord.json",
				"C:/Windows", "..")) {
			assertNotNull(access.check(path), path);
		}
		for (String pattern : List.of("../**", "../../**/*.json", "C:/Users/**", "*.properties", "server.*",
				"config/modpack-*.json")) {
			assertNotNull(access.checkPattern(pattern), pattern);
		}
	}

	@Test
	void toolsRefuseAndRead() throws Exception {
		assertTrue(tools.read("server.properties", 1, 100).startsWith("Отказано"));
		assertTrue(tools.read("config/modpack-bridge.json", 1, 100).startsWith("Отказано"));
		assertTrue(tools.read("../x", 1, 100).startsWith("Отказано"));
		String text = tools.read("config/ftbquests/a.snbt", 1, 100);
		assertTrue(text.contains("1: netherite: 1"), text);
		String listing = tools.list("", "");
		assertTrue(listing.contains("config/"), listing);
		assertTrue(!listing.contains("server.properties"), listing);
		assertTrue(tools.list("", "*.properties").startsWith("Отказано"));
		String grep = tools.grep("netherite|secret", "", "");
		assertTrue(grep.contains("config/ftbquests/a.snbt:1: netherite: 1"), grep);
		assertTrue(!grep.contains("secret"), grep);
		assertTrue(tools.grep("x", "modpack-bridge", "").startsWith("Отказано"));
	}
}
