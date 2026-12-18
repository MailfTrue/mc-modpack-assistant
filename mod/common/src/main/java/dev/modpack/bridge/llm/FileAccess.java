package dev.modpack.bridge.llm;

import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.List;
import java.util.Set;

/**
 * Правила доступа модели к файлам сервера: только чтение, только внутри папки сервера, без секретов.
 * Возвращает null, если путь разрешён, иначе причину отказа (её увидит модель).
 */
public final class FileAccess {
	/** Файлы, которые модели читать незачем: пароли, токены, списки игроков. */
	public static final Set<String> DENIED_FILES = Set.of(
			"server.properties",
			"config/modpack-bridge.json",
			"ops.json",
			"banned-ips.json",
			"banned-players.json",
			"whitelist.json",
			"usercache.json",
			"usernamecache.json");
	public static final List<String> DENIED_SUFFIXES = List.of(".env");
	/** Выгрузка мода, кэш переводов, состояние бота: огромные JSON — модель работает с ними через инструменты pack. */
	public static final List<String> DENIED_DIRS = List.of("modpack-bridge/");

	private final Path serverDir;

	public FileAccess(Path serverDir) {
		this.serverDir = serverDir.toAbsolutePath().normalize();
	}

	public Path serverDir() {
		return serverDir;
	}

	/** Разрешён ли путь (относительный к папке сервера или абсолютный внутри неё). */
	public String check(String raw) {
		if (raw == null) {
			return "некорректный путь";
		}
		Path resolved;
		try {
			String text = raw.strip();
			// Путь с буквой диска (C:/...) на Linux Path.of считает относительным, и «C:/Windows» стал бы
			// подпапкой сервера; это заведомо чужой абсолютный путь. На Windows его разбирает сам Path.of.
			if (java.io.File.separatorChar == '/' && text.matches("^[A-Za-z]:([/\\\\].*)?$")) {
				return "доступна только папка сервера " + serverDir;
			}
			Path path = Path.of(text);
			resolved = (path.isAbsolute() ? path : serverDir.resolve(path)).toAbsolutePath().normalize();
		} catch (RuntimeException e) {
			return "некорректный путь";
		}
		if (!resolved.startsWith(serverDir)) {
			return "доступна только папка сервера " + serverDir;
		}
		String relative = relative(resolved);
		return checkRelative(relative);
	}

	/** Проверка уже относительного пути в POSIX-виде (для результатов обхода папок). */
	public String checkRelative(String relative) {
		if (DENIED_FILES.contains(relative)) {
			return "этот файл закрыт";
		}
		for (String suffix : DENIED_SUFFIXES) {
			if (relative.endsWith(suffix)) {
				return "этот файл закрыт";
			}
		}
		for (String dir : DENIED_DIRS) {
			if ((relative + "/").startsWith(dir)) {
				return "эта папка закрыта — для предметов и рецептов есть инструменты pack (find_item, item_recipes)";
			}
		}
		return null;
	}

	/** Шаблон имени файла (glob) не должен быть абсолютным, выходить наверх или задевать закрытые файлы. */
	public String checkPattern(String pattern) {
		if (pattern == null || pattern.isBlank()) {
			return null;
		}
		if (pattern.contains("..") || pattern.startsWith("/") || pattern.startsWith("\\") || pattern.matches("^[A-Za-z]:.*")) {
			return "шаблон должен быть относительным и без '..'";
		}
		String last = pattern.substring(pattern.lastIndexOf('/') + 1);
		PathMatcher matcher;
		try {
			matcher = FileSystems.getDefault().getPathMatcher("glob:" + last);
		} catch (RuntimeException e) {
			return "некорректный шаблон";
		}
		for (String denied : DENIED_FILES) {
			String name = denied.substring(denied.lastIndexOf('/') + 1);
			if (matcher.matches(Path.of(name))) {
				return "шаблон задевает закрытые файлы";
			}
		}
		return null;
	}

	public Path resolve(String raw) {
		Path path = Path.of(raw.strip());
		return (path.isAbsolute() ? path : serverDir.resolve(path)).toAbsolutePath().normalize();
	}

	public String relative(Path resolved) {
		return serverDir.relativize(resolved).toString().replace('\\', '/');
	}
}
