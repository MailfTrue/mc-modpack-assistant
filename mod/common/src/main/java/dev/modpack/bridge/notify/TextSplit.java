package dev.modpack.bridge.notify;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** Нарезка длинных ответов ИИ под лимит сообщения мессенджера: по абзацам и строкам, не разрывая блоки кода. */
public final class TextSplit {
	private static final Pattern FENCE = Pattern.compile("^```");

	private TextSplit() {
	}

	/** Режет markdown на куски не длиннее limit, не разрывая блоки кода (кроме слишком длинных). */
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

	/** Как str.title() в Python: первая буква каждого слова заглавная, остальные строчные. */
	public static String titleCase(String text) {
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

	/** Маркер предмета [[minecraft:iron_ingot]] → «Iron Ingot» (путь без namespace и папок, в заголовочном регистре). */
	public static String itemName(String path) {
		String last = path.substring(path.lastIndexOf('/') + 1);
		return titleCase(last.replace('_', ' '));
	}

	public static String stripTrailing(String s) {
		int end = s.length();
		while (end > 0 && Character.isWhitespace(s.charAt(end - 1))) {
			end--;
		}
		return s.substring(0, end);
	}

	static String stripNewlines(String s) {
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
}
