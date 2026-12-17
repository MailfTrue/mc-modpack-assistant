package dev.modpack.bridge.telegram;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class TelegramFormatTest {
	@Test
	void inlineMarkup() {
		String html = TelegramFormat.toTelegramHtml("**Жирный** и *курсив*, `код <x>` и [вики](https://wiki.example/a_b)");
		assertEquals("<b>Жирный</b> и <i>курсив</i>, <code>код &lt;x&gt;</code> и <a href=\"https://wiki.example/a_b\">вики</a>", html);
	}

	@Test
	void snakeCaseIsNotItalic() {
		assertEquals("предмет minecraft:iron_ingot_block", TelegramFormat.toTelegramHtml("предмет minecraft:iron_ingot_block"));
	}

	@Test
	void headersListsQuotesAndCodeBlocks() {
		String html = TelegramFormat.toTelegramHtml("## Рецепт\n- первое\n* второе\n> цитата\n\n```\na < b\n```");
		assertEquals("<b>Рецепт</b>\n• первое\n• второе\n<blockquote>цитата</blockquote>\n\n<pre>a &lt; b</pre>", html);
	}

	@Test
	void htmlIsEscaped() {
		assertEquals("a &lt; b &amp; c &gt; d", TelegramFormat.toTelegramHtml("a < b & c > d"));
	}

	@Test
	void tableSeparatorDropped() {
		assertEquals("| a | b |\n| 1 | 2 |", TelegramFormat.toTelegramHtml("| a | b |\n|---|---|\n| 1 | 2 |"));
	}

	@Test
	void splitRespectsLimitAndCodeFences() {
		StringBuilder text = new StringBuilder();
		for (int i = 0; i < 40; i++) {
			text.append("абзац ").append(i).append(" ").append("слово ".repeat(50)).append("\n\n");
		}
		text.append("```\n").append("x = 1\n".repeat(900)).append("```");
		List<String> chunks = TelegramFormat.splitMarkdown(text.toString(), 1000);
		assertTrue(chunks.size() > 5);
		for (String c : chunks) {
			assertTrue(c.length() <= 1010, String.valueOf(c.length()));
			assertEquals(0, count(c, "```") % 2, c);
		}
	}

	private static int count(String text, String part) {
		int n = 0;
		for (int i = text.indexOf(part); i >= 0; i = text.indexOf(part, i + part.length())) {
			n++;
		}
		return n;
	}

	@Test
	void renderFitsTelegram() {
		String text = "строка с **жирным** текстом\n".repeat(1000);
		for (String m : TelegramFormat.render(text)) {
			assertTrue(m.length() <= TelegramFormat.TELEGRAM_LIMIT);
		}
		String heavy = "<".repeat(9000); // каждый символ после экранирования становится в 4 раза длиннее
		List<String> parts = TelegramFormat.render(heavy);
		StringBuilder joined = new StringBuilder();
		for (String p : parts) {
			assertTrue(p.length() <= TelegramFormat.TELEGRAM_LIMIT);
			joined.append(TelegramFormat.stripTags(p));
		}
		assertEquals(heavy, joined.toString());
		StringBuilder formatted = new StringBuilder();
		for (int i = 0; i < 800; i++) {
			formatted.append("- **пункт ").append(i).append("** со `<кодом>` & ссылкой [вики](https://example.com/").append(i).append(")\n");
		}
		List<String> many = TelegramFormat.render(formatted.toString());
		assertTrue(many.size() > 3);
		for (String p : many) {
			assertTrue(p.length() <= TelegramFormat.TELEGRAM_LIMIT);
		}
	}

	@Test
	void longLineSplitAndPlain() {
		for (String c : TelegramFormat.splitMarkdown("a".repeat(450), 100)) {
			assertTrue(c.length() <= 100);
		}
		for (String p : TelegramFormat.splitPlain("строка\n".repeat(2000) + "x".repeat(9000), 1000)) {
			assertTrue(p.length() > 0 && p.length() <= 1000);
		}
	}

	@Test
	void itemMarkersBecomeNames() {
		assertEquals("Нужен Iron Ingot и Tin", TelegramFormat.toTelegramHtml("Нужен [[minecraft:iron_ingot]] и [[#c:ingots/tin]]"));
	}
}
