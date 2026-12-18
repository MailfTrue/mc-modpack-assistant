package dev.modpack.bridge.discord;

import dev.modpack.bridge.notify.Markup;
import dev.modpack.bridge.notify.TextSplit;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Markdown от LLM → markdown Discord (почти без изменений: Discord понимает **жирный**, *курсив*, `код`,
 * блоки кода, списки, цитаты, заголовки и ссылки), плюс экранирование текста из игры и нарезка под 2000 символов.
 */
public final class DiscordFormat {
	public static final int LIMIT = 2000;
	/** Запас: после подстановки названий предметов текст может чуть вырасти. */
	public static final int CHUNK_SOURCE_LIMIT = 1900;

	/** Разметка Discord для общих текстов (события, статус). */
	public static final Markup MARKUP = new Markup() {
		@Override
		public String escape(String text) {
			return DiscordFormat.escape(text);
		}

		@Override
		public String bold(String escaped) {
			return "**" + escaped + "**";
		}

		@Override
		public String italic(String escaped) {
			return "*" + escaped + "*";
		}

		@Override
		public String code(String escaped) {
			return "`" + escaped.replace("\\`", "'") + "`";
		}
	};

	private static final Pattern ITEM = Pattern.compile("\\[\\[#?([a-z0-9_.-]+):([a-z0-9_./-]+)\\]\\]");
	private static final Pattern SPECIAL = Pattern.compile("([\\\\*_~`|])");
	private static final Pattern LINE_START = Pattern.compile("(?m)^(\\s*)([>#-])");
	private static final Pattern TABLE_SEPARATOR = Pattern.compile("^\\s*\\|?[\\s:|-]+\\|[\\s:|-]*$");
	private static final Pattern MANY_NEWLINES = Pattern.compile("\n{3,}");

	private DiscordFormat() {
	}

	/** Текст из игры (ник, сообщение) так, чтобы Discord не принял его за разметку. */
	public static String escape(String text) {
		String escaped = SPECIAL.matcher(text).replaceAll("\\\\$1");
		return LINE_START.matcher(escaped).replaceAll("$1\\\\$2");
	}

	/** Ответ ИИ под Discord: маркеры предметов → названия, таблицы (их Discord не рисует) — без строки-разделителя. */
	public static String toDiscordMarkdown(String markdown) {
		Matcher items = ITEM.matcher(markdown);
		StringBuilder sb = new StringBuilder();
		while (items.find()) {
			items.appendReplacement(sb, Matcher.quoteReplacement(TextSplit.itemName(items.group(2))));
		}
		items.appendTail(sb);
		List<String> out = new ArrayList<>();
		boolean inCode = false;
		for (String line : sb.toString().strip().split("\n", -1)) {
			if (line.strip().startsWith("```")) {
				inCode = !inCode;
			} else if (!inCode && TABLE_SEPARATOR.matcher(line).matches()) {
				continue;
			}
			out.add(line);
		}
		return MANY_NEWLINES.matcher(String.join("\n", out)).replaceAll("\n\n");
	}

	/** Готовые к отправке сообщения, каждое не длиннее лимита Discord; блоки кода не рвутся. */
	public static List<String> render(String markdown) {
		return render(markdown, LIMIT);
	}

	public static List<String> render(String markdown, int limit) {
		List<String> out = new ArrayList<>();
		for (String chunk : TextSplit.splitMarkdown(markdown, Math.min(CHUNK_SOURCE_LIMIT, limit))) {
			out.addAll(renderChunk(chunk, limit));
		}
		return out;
	}

	private static List<String> renderChunk(String chunk, int limit) {
		String text = toDiscordMarkdown(chunk);
		if (text.length() <= limit) {
			return text.isBlank() ? List.of() : List.of(text);
		}
		List<String> smaller = TextSplit.splitMarkdown(chunk, Math.max(chunk.length() / 2, 1));
		if (smaller.size() <= 1) {
			return TextSplit.splitPlain(text, limit);
		}
		List<String> out = new ArrayList<>();
		for (String piece : smaller) {
			out.addAll(renderChunk(piece, limit));
		}
		return out;
	}

	/** Обрезать до лимита с многоточием (для коротких служебных сообщений). */
	public static String clip(String text, int limit) {
		return text.length() <= limit ? text : text.substring(0, Math.max(0, limit - 1)) + "…";
	}
}
