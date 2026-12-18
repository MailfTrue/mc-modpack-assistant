package dev.modpack.bridge.discord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.modpack.bridge.notify.EventText;
import dev.modpack.bridge.notify.ServerEvent;
import dev.modpack.bridge.notify.StatusBoard;
import java.util.List;
import org.junit.jupiter.api.Test;

class DiscordFormatTest {
	@Test
	void escapesMarkdownInGameText() {
		assertEquals("\\*\\*Vasya\\_the\\_Great\\*\\*", DiscordFormat.escape("**Vasya_the_Great**"));
		assertEquals("a \\~\\~b\\~\\~ \\`c\\` \\|\\|d\\|\\| \\\\", DiscordFormat.escape("a ~~b~~ `c` ||d|| \\"));
		assertEquals("\\# не заголовок\n\\> не цитата\n\\- не список", DiscordFormat.escape("# не заголовок\n> не цитата\n- не список"));
		assertEquals("обычный текст: привет!", DiscordFormat.escape("обычный текст: привет!"));
	}

	@Test
	void eventsAndStatusInDiscordMarkup() {
		assertEquals("➕ **\\*Vasya\\*** зашёл на сервер", EventText.format(ServerEvent.player("join", "*Vasya*"), DiscordFormat.MARKUP));
		assertEquals("💬 **Vasya**: \\*\\*не жирный\\*\\*", EventText.format(ServerEvent.chat("Vasya", "**не жирный**"), DiscordFormat.MARKUP));
		assertEquals("🏅 **Vasya** получил достижение **[Diamonds!]**\n*Acquire diamonds*",
				EventText.format(ServerEvent.advancement("Vasya", "Diamonds!", "Acquire diamonds", "task"), DiscordFormat.MARKUP));
		String status = StatusBoard.render(new StatusBoard.ServerState(StatusBoard.Phase.ONLINE, List.of("zed", "Alice"), 20),
				"Pack", "mc.example.com", DiscordFormat.MARKUP);
		assertEquals(List.of("🟢 **Сервер онлайн**", "👥 Игроки 2/20: Alice, zed", "🌐 Адрес: `mc.example.com`", "🧩 Pack"),
				List.of(status.split("\n")));
	}

	@Test
	void itemMarkersAndTablesInAnswers() {
		assertEquals("Нужен Iron Ingot и Tin", DiscordFormat.toDiscordMarkdown("Нужен [[minecraft:iron_ingot]] и [[#c:ingots/tin]]"));
		assertEquals("| a | b |\n| 1 | 2 |", DiscordFormat.toDiscordMarkdown("| a | b |\n|---|---|\n| 1 | 2 |"));
		// Внутри блока кода строки не трогаем, разметка проходит как есть.
		String code = "```\n|---|---|\n```\n**жирный** и `код`";
		assertEquals(code, DiscordFormat.toDiscordMarkdown(code));
	}

	@Test
	void renderFitsLimitAndKeepsCodeFencesBalanced() {
		StringBuilder text = new StringBuilder();
		for (int i = 0; i < 40; i++) {
			text.append("абзац ").append(i).append(" ").append("слово ".repeat(50)).append("\n\n");
		}
		text.append("```\n").append("x = 1\n".repeat(900)).append("```");
		List<String> chunks = DiscordFormat.render(text.toString());
		assertTrue(chunks.size() > 5);
		for (String c : chunks) {
			assertTrue(c.length() <= DiscordFormat.LIMIT, String.valueOf(c.length()));
			assertEquals(0, count(c, "```") % 2, c);
		}
		List<String> single = DiscordFormat.render("короткий ответ");
		assertEquals(List.of("короткий ответ"), single);
		for (String c : DiscordFormat.render("x".repeat(9000))) {
			assertTrue(c.length() <= DiscordFormat.LIMIT);
		}
		assertFalse(DiscordFormat.render("   \n\n ").iterator().hasNext());
	}

	@Test
	void clip() {
		assertEquals("abc", DiscordFormat.clip("abc", 5));
		assertEquals("abcd…", DiscordFormat.clip("abcdefgh", 5));
	}

	private static int count(String text, String part) {
		int n = 0;
		for (int i = text.indexOf(part); i >= 0; i = text.indexOf(part, i + part.length())) {
			n++;
		}
		return n;
	}
}
