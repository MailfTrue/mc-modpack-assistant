package dev.modpack.bridge.knowledge;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Разбор SNBT в варианте FTB Quests: ключи без кавычек, разделители — запятые или переводы строк,
 * числа с суффиксами (1L, 0.5d, 1b), типизированные массивы [I; 1, 2].
 * Результат: Map (LinkedHashMap), List, String, Long, Double, Boolean.
 */
public final class Snbt {
	private static final Pattern NUMBER = Pattern.compile("^[-+]?(\\d+\\.?\\d*|\\.\\d+)([eE][-+]?\\d+)?[bBsSlLfFdD]?$");
	private static final String DELIMITERS = " \t\r\n,{}[]";

	public static final class SnbtException extends RuntimeException {
		SnbtException(String message) {
			super(message);
		}
	}

	private final String text;
	private int pos;

	private Snbt(String text) {
		this.text = text;
	}

	public static Object parse(String text) {
		Snbt parser = new Snbt(text);
		Object value = parser.value();
		parser.skip();
		if (parser.pos != text.length()) {
			throw new SnbtException("лишние данные на позиции " + parser.pos);
		}
		return value;
	}

	/** Разобрать и вернуть compound; любой другой корень — пустая карта. */
	@SuppressWarnings("unchecked")
	public static Map<String, Object> parseCompound(String text) {
		Object value = parse(text);
		return value instanceof Map<?, ?> map ? (Map<String, Object>) map : new LinkedHashMap<>();
	}

	private void skip() {
		while (pos < text.length() && " \t\r\n,".indexOf(text.charAt(pos)) >= 0) {
			pos++;
		}
	}

	private char peek() {
		skip();
		if (pos >= text.length()) {
			throw new SnbtException("неожиданный конец");
		}
		return text.charAt(pos);
	}

	private Object value() {
		char c = peek();
		if (c == '{') {
			return compound();
		}
		if (c == '[') {
			return list();
		}
		if (c == '"' || c == '\'') {
			return string();
		}
		return bare();
	}

	private Map<String, Object> compound() {
		pos++;
		Map<String, Object> out = new LinkedHashMap<>();
		while (peek() != '}') {
			char c = peek();
			String key = (c == '"' || c == '\'') ? string() : word(true);
			if (peek() != ':') {
				throw new SnbtException("ожидалось ':' после ключа '" + key + "' на позиции " + pos);
			}
			pos++;
			out.put(key, value());
		}
		pos++;
		return out;
	}

	private List<Object> list() {
		pos++;
		if (pos + 1 < text.length() && "BIL".indexOf(text.charAt(pos)) >= 0 && text.charAt(pos + 1) == ';') {
			pos += 2;
		}
		List<Object> out = new ArrayList<>();
		while (peek() != ']') {
			out.add(value());
		}
		pos++;
		return out;
	}

	private String string() {
		char quote = text.charAt(pos);
		pos++;
		StringBuilder sb = new StringBuilder();
		while (pos < text.length()) {
			char c = text.charAt(pos);
			if (c == '\\' && pos + 1 < text.length()) {
				char next = text.charAt(pos + 1);
				sb.append(next == 'n' ? '\n' : next == 't' ? '\t' : next);
				pos += 2;
				continue;
			}
			if (c == quote) {
				pos++;
				return sb.toString();
			}
			sb.append(c);
			pos++;
		}
		throw new SnbtException("незакрытая строка");
	}

	private String word(boolean key) {
		int start = pos;
		while (pos < text.length() && DELIMITERS.indexOf(text.charAt(pos)) < 0) {
			if (key && text.charAt(pos) == ':') {
				break;
			}
			pos++;
		}
		if (start == pos) {
			throw new SnbtException("ожидалось значение на позиции " + pos);
		}
		return text.substring(start, pos);
	}

	private Object bare() {
		String token = word(false);
		if (token.equals("true") || token.equals("false")) {
			return token.equals("true");
		}
		if (NUMBER.matcher(token).matches()) {
			char last = token.charAt(token.length() - 1);
			boolean suffixed = Character.isLetter(last);
			String number = suffixed ? token.substring(0, token.length() - 1) : token;
			boolean isFloat = number.contains(".") || number.contains("e") || number.contains("E")
					|| "fFdD".indexOf(last) >= 0;
			try {
				return isFloat ? (Object) Double.parseDouble(number) : (Object) Long.parseLong(number);
			} catch (NumberFormatException e) {
				return token;
			}
		}
		return token;
	}
}
