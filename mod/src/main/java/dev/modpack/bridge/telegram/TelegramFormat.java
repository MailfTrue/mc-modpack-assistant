package dev.modpack.bridge.telegram;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Markdown от LLM → HTML-разметка Telegram, плюс нарезка длинных ответов. */
public final class TelegramFormat {
	public static final int TELEGRAM_LIMIT = 4096;
	/** Запас под теги, которые добавляются при конвертации. */
	public static final int CHUNK_SOURCE_LIMIT = 3500;

	private static final Pattern FENCE = Pattern.compile("^```");
	private static final Pattern ITEM = Pattern.compile("\\[\\[#?([a-z0-9_.-]+):([a-z0-9_./-]+)\\]\\]");
	private static final Pattern CODE_BLOCK = Pattern.compile("```[^\\n`]*\\n?(.*?)```", Pattern.DOTALL);
	private static final Pattern INLINE_CODE = Pattern.compile("`([^`\\n]+)`");
	private static final Pattern LINK = Pattern.compile("\\[([^\\]\\n]+)\\]\\((https?://[^\\s)]+)\\)");
	private static final Pattern BOLD = Pattern.compile("\\*\\*(.+?)\\*\\*|__(.+?)__");
	private static final Pattern ITALIC = Pattern.compile(
			"(?<![\\p{L}\\p{N}_*])\\*(?!\\s)([^*\\n]+?)(?<!\\s)\\*(?![\\p{L}\\p{N}_*])"
					+ "|(?<![\\p{L}\\p{N}_])_(?!\\s)([^_\\n]+?)(?<!\\s)_(?![\\p{L}\\p{N}_])");
	private static final Pattern STRIKE = Pattern.compile("~~(.+?)~~");
	private static final Pattern HEADER = Pattern.compile("^\\s{0,3}#{1,6}\\s+(.*?)\\s*#*\\s*$");
	private static final Pattern BULLET = Pattern.compile("^(\\s*)[-*+]\\s+");
	private static final Pattern RULE = Pattern.compile("^\\s*([-*_])(\\s*\\1){2,}\\s*$");
	private static final Pattern TABLE_SEPARATOR = Pattern.compile("^\\s*\\|?[\\s:|-]+\\|[\\s:|-]*$");
	private static final Pattern MANY_NEWLINES = Pattern.compile("\n{3,}");
	private static final Pattern BLOCK_REF = Pattern.compile("\u0000B(\\d+)\u0000");
	private static final Pattern CODE_REF = Pattern.compile("\u0000C(\\d+)\u0000");
	private static final Pattern TAG = Pattern.compile("<[^>]+>");

	private TelegramFormat() {
	}

	public static String escape(String text) {
		return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
	}

	static String escapeAttr(String text) {
		return escape(text).replace("\"", "&quot;");
	}

	/** Упрощённая конвертация: Telegram понимает только b/i/s/code/pre/a/blockquote. */
	public static String toTelegramHtml(String markdown) {
		List<String> blocks = new ArrayList<>();
		// Маркеры предметов для игры ([[minecraft:iron_ingot]]) → «Iron Ingot».
		Matcher items = ITEM.matcher(markdown);
		StringBuilder sb = new StringBuilder();
		while (items.find()) {
			String path = items.group(2);
			String last = path.substring(path.lastIndexOf('/') + 1);
			items.appendReplacement(sb, Matcher.quoteReplacement(titleCase(last.replace('_', ' '))));
		}
		items.appendTail(sb);
		markdown = sb.toString().strip();

		Matcher code = CODE_BLOCK.matcher(markdown);
		sb = new StringBuilder();
		while (code.find()) {
			blocks.add("<pre>" + escape(stripTrailing(code.group(1))) + "</pre>");
			code.appendReplacement(sb, Matcher.quoteReplacement("\u0000B" + (blocks.size() - 1) + "\u0000"));
		}
		code.appendTail(sb);
		String text = sb.toString();

		List<String> out = new ArrayList<>();
		List<String> quote = new ArrayList<>();
		for (String line : text.split("\n", -1)) {
			if (line.stripLeading().startsWith(">")) {
				quote.add(inline(line.stripLeading().substring(1).stripLeading()));
				continue;
			}
			flushQuote(out, quote);
			if (RULE.matcher(line).matches() || TABLE_SEPARATOR.matcher(line).matches()) {
				continue;
			}
			Matcher header = HEADER.matcher(line);
			if (header.matches()) {
				out.add("<b>" + inline(header.group(1)) + "</b>");
				continue;
			}
			Matcher bullet = BULLET.matcher(line);
			if (bullet.find()) {
				line = bullet.group(1) + "• " + line.substring(bullet.end());
			}
			out.add(inline(line));
		}
		flushQuote(out, quote);
		String result = MANY_NEWLINES.matcher(String.join("\n", out)).replaceAll("\n\n");
		Matcher refs = BLOCK_REF.matcher(result);
		sb = new StringBuilder();
		while (refs.find()) {
			refs.appendReplacement(sb, Matcher.quoteReplacement(blocks.get(Integer.parseInt(refs.group(1)))));
		}
		refs.appendTail(sb);
		return sb.toString();
	}

	private static void flushQuote(List<String> out, List<String> quote) {
		if (!quote.isEmpty()) {
			out.add("<blockquote>" + String.join("\n", quote) + "</blockquote>");
			quote.clear();
		}
	}

	private static String inline(String text) {
		List<String> codes = new ArrayList<>();
		Matcher m = INLINE_CODE.matcher(text);
		StringBuilder sb = new StringBuilder();
		while (m.find()) {
			codes.add("<code>" + escape(m.group(1)) + "</code>");
			m.appendReplacement(sb, Matcher.quoteReplacement("\u0000C" + (codes.size() - 1) + "\u0000"));
		}
		m.appendTail(sb);
		text = escape(sb.toString());
		text = replace(LINK, text, mm -> "<a href=\"" + escapeAttr(mm.group(2)) + "\">" + mm.group(1) + "</a>");
		text = replace(BOLD, text, mm -> "<b>" + (mm.group(1) != null ? mm.group(1) : mm.group(2)) + "</b>");
		text = replace(ITALIC, text, mm -> "<i>" + (mm.group(1) != null ? mm.group(1) : mm.group(2)) + "</i>");
		text = replace(STRIKE, text, mm -> "<s>" + mm.group(1) + "</s>");
		return replace(CODE_REF, text, mm -> codes.get(Integer.parseInt(mm.group(1))));
	}

	private interface Replacer {
		String apply(Matcher m);
	}

	private static String replace(Pattern pattern, String text, Replacer replacer) {
		Matcher m = pattern.matcher(text);
		StringBuilder sb = new StringBuilder();
		while (m.find()) {
			m.appendReplacement(sb, Matcher.quoteReplacement(replacer.apply(m)));
		}
		m.appendTail(sb);
		return sb.toString();
	}

	/** Режет по абзацам и строкам, не разрывая блоки кода (кроме слишком длинных). */
	public static List<String> splitMarkdown(String markdown, int limit) {
		List<String> pieces = new ArrayList<>();
		List<String> current = new ArrayList<>();
		int[] size = {0};
		boolean[] inCode = {false};
		String[] fence = {"```"};

		Runnable flush = () -> {
			if (!current.isEmpty()) {
				String chunk = String.join("\n", current);
				if (inCode[0]) {
					chunk += "\n```";
				}
				if (!chunk.isBlank()) {
					pieces.add(stripNewlines(chunk));
				}
				current.clear();
				size[0] = 0;
			}
		};

		for (String line : markdown.strip().split("\n", -1)) {
			while (line.length() > limit) {
				flush.run();
				pieces.add(line.substring(0, limit));
				line = line.substring(limit);
			}
			if (size[0] + line.length() + 1 > limit) {
				boolean reopen = inCode[0];
				flush.run();
				if (reopen) {
					current.add(fence[0]);
					size[0] = fence[0].length() + 1;
				}
			}
			if (FENCE.matcher(line.strip()).find()) {
				if (!inCode[0]) {
					fence[0] = line.strip();
				}
				inCode[0] = !inCode[0];
			}
			current.add(line);
			size[0] += line.length() + 1;
		}
		inCode[0] = false;
		flush.run();
		return pieces;
	}

	public static List<String> splitMarkdown(String markdown) {
		return splitMarkdown(markdown, CHUNK_SOURCE_LIMIT);
	}

	/**
	 * Готовые к отправке HTML-сообщения, каждое гарантированно не длиннее лимита Telegram.
	 * После конвертации текст растёт (экранирование, теги), поэтому кусок, не влезший в лимит,
	 * режем мельче и конвертируем заново.
	 */
	public static List<String> render(String markdown) {
		return render(markdown, TELEGRAM_LIMIT);
	}

	public static List<String> render(String markdown, int limit) {
		List<String> out = new ArrayList<>();
		for (String chunk : splitMarkdown(markdown)) {
			out.addAll(renderChunk(chunk, limit));
		}
		return out;
	}

	private static List<String> renderChunk(String chunk, int limit) {
		String html = toTelegramHtml(chunk);
		if (html.length() <= limit) {
			return html.isBlank() ? List.of() : List.of(html);
		}
		List<String> smaller = splitMarkdown(chunk, Math.max(chunk.length() / 2, 1));
		if (smaller.size() <= 1) {
			// Один неделимый кусок (например, одна очень длинная строка) — режем «в лоб» как обычный текст.
			List<String> out = new ArrayList<>();
			for (String part : splitPlain(chunk, limit / 5)) {
				out.add(escape(part));
			}
			return out;
		}
		List<String> out = new ArrayList<>();
		for (String piece : smaller) {
			out.addAll(renderChunk(piece, limit));
		}
		return out;
	}

	/** Простой текст на куски не длиннее limit — по строкам, длинные строки — жёстко. */
	public static List<String> splitPlain(String text, int limit) {
		List<String> pieces = new ArrayList<>();
		String current = "";
		for (String line : text.split("\n", -1)) {
			while (line.length() > limit) {
				if (!current.isEmpty()) {
					pieces.add(current);
					current = "";
				}
				pieces.add(line.substring(0, limit));
				line = line.substring(limit);
			}
			String candidate = current.isEmpty() ? line : current + "\n" + line;
			if (candidate.length() > limit) {
				pieces.add(current);
				current = line;
			} else {
				current = candidate;
			}
		}
		if (!current.isBlank()) {
			pieces.add(current);
		}
		List<String> out = new ArrayList<>();
		for (String p : pieces) {
			if (!p.isBlank()) {
				out.add(p);
			}
		}
		return out;
	}

	public static List<String> splitPlain(String text) {
		return splitPlain(text, TELEGRAM_LIMIT);
	}

	/** Снять HTML-теги и раскрыть сущности (запасной вариант, если Telegram не принял разметку). */
	public static String stripTags(String html) {
		return TAG.matcher(html).replaceAll("").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
				.replace("&#x27;", "'").replace("&amp;", "&");
	}

	/** Как str.title() в Python: первая буква каждого слова заглавная, остальные строчные. */
	static String titleCase(String text) {
		StringBuilder sb = new StringBuilder();
		boolean start = true;
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			if (Character.isLetter(c)) {
				sb.append(start ? Character.toUpperCase(c) : Character.toLowerCase(c));
				start = false;
			} else {
				sb.append(c);
				start = true;
			}
		}
		return sb.toString();
	}

	private static String stripTrailing(String s) {
		int end = s.length();
		while (end > 0 && Character.isWhitespace(s.charAt(end - 1))) {
			end--;
		}
		return s.substring(0, end);
	}

	private static String stripNewlines(String s) {
		int start = 0;
		int end = s.length();
		while (start < end && s.charAt(start) == '\n') {
			start++;
		}
		while (end > start && s.charAt(end - 1) == '\n') {
			end--;
		}
		return s.substring(start, end);
	}

	static String lower(String s) {
		return s.toLowerCase(Locale.ROOT);
	}
}
