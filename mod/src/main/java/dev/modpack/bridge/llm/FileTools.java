package dev.modpack.bridge.llm;

import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/** Инструменты чтения файлов сервера для модели: list_files, read_file, grep_files. Всё через {@link FileAccess}. */
public final class FileTools {
	private static final int MAX_READ_CHARS = 60_000;
	private static final int MAX_LIST = 200;
	private static final int MAX_MATCHES = 60;
	private static final int MAX_LINE_CHARS = 300;
	private static final long MAX_GREP_FILE_BYTES = 8L * 1024 * 1024;
	private static final int MAX_DEPTH = 6;

	private final FileAccess access;

	public FileTools(FileAccess access) {
		this.access = access;
	}

	public List<LlmTool> tools() {
		return List.of(listFiles(), readFile(), grepFiles());
	}

	private LlmTool listFiles() {
		return LlmTool.of("list_files",
				"Список файлов и папок сервера. path — папка относительно корня сервера (пусто — корень); "
						+ "glob — фильтр по имени, например '*.toml' или '**/*.json' (ищет рекурсивно).",
				LlmTool.Schema.object()
						.string("path", "папка, например 'config' или 'datapacks'")
						.string("glob", "шаблон имени файла, например '*.json'")
						.build(),
				input -> list(LlmTool.string(input, "path"), LlmTool.string(input, "glob")));
	}

	private LlmTool readFile() {
		return LlmTool.of("read_file",
				"Прочитать текстовый файл сервера (конфиг, датапак, лог). offset — с какой строки (с 1), "
						+ "limit — сколько строк (по умолчанию весь файл, но не больше ~60 тыс. символов).",
				LlmTool.Schema.object()
						.string("path", "путь относительно корня сервера, например 'config/ftbquests.snbt'")
						.integer("offset", "первая строка, с 1", 1, null)
						.integer("limit", "сколько строк", 1, null)
						.required("path")
						.build(),
				input -> read(LlmTool.string(input, "path"), LlmTool.integer(input, "offset", 1),
						LlmTool.integer(input, "limit", Integer.MAX_VALUE)));
	}

	private LlmTool grepFiles() {
		return LlmTool.of("grep_files",
				"Поиск текста (регулярное выражение, без учёта регистра) по файлам сервера. "
						+ "path — файл или папка (пусто — корень); glob — фильтр имён, например '*.log'.",
				LlmTool.Schema.object()
						.string("pattern", "что искать, например 'Exception|Error' или 'ae2:'")
						.string("path", "файл или папка, например 'logs/latest.log' или 'config'")
						.string("glob", "шаблон имени файла")
						.required("pattern")
						.build(),
				input -> grep(LlmTool.string(input, "pattern"), LlmTool.string(input, "path"), LlmTool.string(input, "glob")));
	}

	String list(String rawPath, String glob) throws IOException {
		String path = rawPath.isBlank() ? "." : rawPath;
		String denied = access.check(path);
		if (denied != null) {
			return "Отказано: " + denied;
		}
		denied = access.checkPattern(glob);
		if (denied != null) {
			return "Отказано: " + denied;
		}
		Path dir = access.resolve(path);
		if (!Files.isDirectory(dir)) {
			return Files.exists(dir) ? "Это файл, а не папка: " + access.relative(dir) : "Папки нет: " + rawPath;
		}
		boolean recursive = glob.contains("**");
		PathMatcher matcher = glob.isBlank() ? null : FileSystems.getDefault().getPathMatcher("glob:" + glob);
		List<String> lines = new ArrayList<>();
		int total = 0;
		try (Stream<Path> stream = recursive ? Files.walk(dir, MAX_DEPTH) : Files.list(dir)) {
			for (Path child : (Iterable<Path>) stream.sorted()::iterator) {
				if (child.equals(dir)) {
					continue;
				}
				String relative = access.relative(child);
				if (access.checkRelative(relative) != null) {
					continue;
				}
				Path forMatch = recursive ? dir.relativize(child) : child.getFileName();
				if (matcher != null && !matcher.matches(forMatch)) {
					continue;
				}
				total++;
				if (lines.size() < MAX_LIST) {
					boolean isDir = Files.isDirectory(child);
					String name = recursive ? relative : child.getFileName().toString();
					lines.add(isDir ? name + "/" : name + " (" + size(child) + ")");
				}
			}
		}
		if (lines.isEmpty()) {
			return "Пусто: " + (path.equals(".") ? "корень сервера" : rawPath);
		}
		String head = "Папка " + (path.equals(".") ? "сервера" : access.relative(dir)) + ":\n";
		String tail = total > lines.size() ? "\n… и ещё " + (total - lines.size()) : "";
		return head + String.join("\n", lines) + tail;
	}

	String read(String rawPath, int offset, int limit) throws IOException {
		String denied = access.check(rawPath);
		if (denied != null) {
			return "Отказано: " + denied;
		}
		Path file = access.resolve(rawPath);
		if (!Files.isRegularFile(file)) {
			return Files.isDirectory(file) ? "Это папка — используй list_files." : "Файла нет: " + rawPath;
		}
		List<String> all;
		try {
			all = Files.readAllLines(file, StandardCharsets.UTF_8);
		} catch (IOException e) {
			// бинарный или не UTF-8 файл
			byte[] bytes = Files.readAllBytes(file);
			all = List.of(new String(bytes, StandardCharsets.ISO_8859_1).split("\n", -1));
		}
		int from = Math.max(1, offset) - 1;
		if (from >= all.size()) {
			return "В файле всего " + all.size() + " строк.";
		}
		int to = (int) Math.min(all.size(), (long) from + Math.max(1, limit));
		StringBuilder out = new StringBuilder();
		boolean clipped = false;
		for (int i = from; i < to; i++) {
			String line = all.get(i);
			if (out.length() + line.length() > MAX_READ_CHARS) {
				clipped = true;
				to = i;
				break;
			}
			out.append(i + 1).append(": ").append(line).append('\n');
		}
		if (clipped || to < all.size()) {
			out.append("… (показаны строки ").append(from + 1).append("–").append(to).append(" из ").append(all.size())
					.append("; продолжение — offset=").append(to + 1).append(")");
		}
		return out.toString();
	}

	String grep(String rawPattern, String rawPath, String glob) throws IOException {
		if (rawPattern.isBlank()) {
			return "Нужен pattern.";
		}
		Pattern pattern;
		try {
			pattern = Pattern.compile(rawPattern, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
		} catch (PatternSyntaxException e) {
			pattern = Pattern.compile(Pattern.quote(rawPattern), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
		}
		String path = rawPath.isBlank() ? "." : rawPath;
		String denied = access.check(path);
		if (denied != null) {
			return "Отказано: " + denied;
		}
		denied = access.checkPattern(glob);
		if (denied != null) {
			return "Отказано: " + denied;
		}
		Path root = access.resolve(path);
		if (!Files.exists(root)) {
			return "Пути нет: " + rawPath;
		}
		PathMatcher matcher = glob.isBlank() ? null : FileSystems.getDefault().getPathMatcher("glob:" + glob);
		List<String> hits = new ArrayList<>();
		int[] total = {0};
		int filesScanned = 0;
		try (Stream<Path> stream = Files.isDirectory(root) ? Files.walk(root, MAX_DEPTH) : Stream.of(root)) {
			for (Path file : (Iterable<Path>) stream.sorted()::iterator) {
				if (!Files.isRegularFile(file)) {
					continue;
				}
				String relative = access.relative(file);
				if (access.checkRelative(relative) != null) {
					continue;
				}
				if (matcher != null && !matcher.matches(file.getFileName())
						&& !matcher.matches(Files.isDirectory(root) ? root.relativize(file) : file.getFileName())) {
					continue;
				}
				if (Files.size(file) > MAX_GREP_FILE_BYTES || looksBinary(file)) {
					continue;
				}
				filesScanned++;
				grepFile(file, relative, pattern, hits, total);
				if (hits.size() >= MAX_MATCHES && Files.isDirectory(root)) {
					break;
				}
			}
		}
		if (hits.isEmpty()) {
			return "Ничего не найдено по '" + rawPattern + "' (" + filesScanned + " файлов).";
		}
		String tail = total[0] > hits.size() ? "\n… совпадений всего " + total[0] + ", показаны первые " + hits.size() : "";
		return String.join("\n", hits) + tail;
	}

	private static void grepFile(Path file, String relative, Pattern pattern, List<String> hits, int[] total)
			throws IOException {
		List<String> lines;
		try {
			lines = Files.readAllLines(file, StandardCharsets.UTF_8);
		} catch (IOException e) {
			return;
		}
		for (int i = 0; i < lines.size(); i++) {
			String line = lines.get(i);
			if (pattern.matcher(line).find()) {
				total[0]++;
				if (hits.size() < MAX_MATCHES) {
					String shown = line.strip();
					if (shown.length() > MAX_LINE_CHARS) {
						shown = shown.substring(0, MAX_LINE_CHARS) + "…";
					}
					hits.add(relative + ":" + (i + 1) + ": " + shown);
				}
			}
		}
	}

	private static boolean looksBinary(Path file) {
		String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
		return name.endsWith(".jar") || name.endsWith(".zip") || name.endsWith(".png") || name.endsWith(".dat")
				|| name.endsWith(".mca") || name.endsWith(".db") || name.endsWith(".gz") || name.endsWith(".class")
				|| name.endsWith(".ogg") || name.endsWith(".lock") || name.endsWith(".nbt") || name.endsWith(".jpg");
	}

	private static String size(Path file) {
		try {
			long bytes = Files.size(file);
			if (bytes < 1024) {
				return bytes + " B";
			}
			if (bytes < 1024 * 1024) {
				return (bytes / 1024) + " KB";
			}
			return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024));
		} catch (IOException e) {
			return "?";
		}
	}
}
