package dev.modpack.bridge.knowledge;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Квесты FTB Quests: читаемый текст из config/ftbquests и прогресс команд из world/ftbquests. */
public final class Quests {
	private static final Logger LOG = LoggerFactory.getLogger("modpack-bridge/quests");
	public static final String QUESTS_DIR = "config/ftbquests/quests";
	/** Прогресс FTB лежит в <мир>/ftbquests; имя мира — level-name из server.properties, по умолчанию world. */
	public static final String PROGRESS_DIR = "world/ftbquests";
	/** Английские оригиналы квестов, если на сервер положен перевод (русская локализация сборки). */
	public static final String ORIGINAL_DIR = "modpack-bridge/quests-original/quests";
	public static final int MAX_DESCRIPTION = 1500;

	private static final Pattern FORMAT = Pattern.compile("[&§][0-9a-fk-or]", Pattern.CASE_INSENSITIVE);
	private static final Pattern LANGUAGE_MARKER =
			Pattern.compile("^(English|Español|Espanol|Português|Русский)$", Pattern.CASE_INSENSITIVE);
	private static final Pattern MANY_NEWLINES = Pattern.compile("\n{3,}");

	public static final class Quest {
		public final String id;
		public final String chapterId;
		public final String chapter;
		public final String group;
		public final String title;
		public final String subtitle;
		public final String description;
		public final List<String> tasks;
		public final List<String> rewards;
		public final List<String> dependencies;
		public final int minDependencies;
		public final List<String> taskIds;
		/** Английский оригинал (если квесты на сервере переведены): для поиска на обоих языках. */
		public String titleEn = "";
		public String chapterEn = "";
		public String descriptionEn = "";

		public Quest(String id, String chapterId, String chapter, String group, String title, String subtitle,
				String description, List<String> tasks, List<String> rewards, List<String> dependencies,
				int minDependencies, List<String> taskIds) {
			this.id = id;
			this.chapterId = chapterId;
			this.chapter = chapter;
			this.group = group;
			this.title = title;
			this.subtitle = subtitle;
			this.description = description;
			this.tasks = List.copyOf(tasks);
			this.rewards = List.copyOf(rewards);
			this.dependencies = List.copyOf(dependencies);
			this.minDependencies = minDependencies;
			this.taskIds = List.copyOf(taskIds);
		}

		/** Короткий конструктор для тестов и прогресса. */
		public Quest(String id, String chapterId, String chapter, String group, String title,
				List<String> dependencies, int minDependencies) {
			this(id, chapterId, chapter, group, title, "", "", List.of(), List.of(), dependencies, minDependencies, List.of());
		}
	}

	public record Team(String name, Map<String, Long> completed) {
	}

	private Quests() {
	}

	public static String clean(String text) {
		return FORMAT.matcher(text.replace("\\&", "&")).replaceAll("").strip();
	}

	/** Квесты сервера: Waybound, если он стоит (у Better MC v65+ папка ftbquests — мёртвый остаток), иначе FTB Quests;
	 * если рядом лежат английские оригиналы (ORIGINAL_DIR), добавляет их к каждому квесту. */
	public static List<Quest> load(Path serverDir) {
		if (Waybound.present(serverDir)) {
			return Waybound.load(serverDir);
		}
		List<Quest> quests = loadFrom(serverDir.resolve(QUESTS_DIR));
		Path originalDir = serverDir.resolve(ORIGINAL_DIR);
		if (Files.isDirectory(originalDir)) {
			Map<String, Quest> originals = new HashMap<>();
			for (Quest q : loadFrom(originalDir)) {
				originals.put(q.id, q);
			}
			for (Quest quest : quests) {
				Quest original = originals.get(quest.id);
				if (original != null) {
					quest.titleEn = original.title;
					quest.chapterEn = original.chapter;
					quest.descriptionEn = original.description;
				}
			}
		}
		return quests;
	}

	@SuppressWarnings("unchecked")
	private static List<Quest> loadFrom(Path base) {
		Map<String, String> groups = new HashMap<>();
		Path groupsFile = base.resolve("chapter_groups.snbt");
		if (Files.exists(groupsFile)) {
			try {
				for (Object g : list(read(groupsFile).get("chapter_groups"))) {
					if (g instanceof Map<?, ?> group) {
						groups.put(str(group.get("id")), clean(str(group.get("title"))));
					}
				}
			} catch (IOException | RuntimeException e) {
				LOG.warn("квесты: не разобрать chapter_groups.snbt: {}", e.toString());
			}
		}
		List<Quest> quests = new ArrayList<>();
		for (Path path : snbtFiles(base.resolve("chapters"))) {
			Map<String, Object> chapter;
			try {
				chapter = read(path);
			} catch (IOException | RuntimeException e) {
				LOG.warn("квесты: не разобрать {}: {}", path.getFileName(), e.toString());
				continue;
			}
			String fileStem = path.getFileName().toString().replaceFirst("\\.snbt$", "");
			String chapterTitle = clean(str(chapter.get("title")));
			if (chapterTitle.isEmpty()) {
				chapterTitle = clean(chapter.get("filename") == null ? fileStem : str(chapter.get("filename")));
			}
			String group = groups.getOrDefault(str(chapter.get("group")), "");
			for (Object raw : list(chapter.get("quests"))) {
				if (raw instanceof Map<?, ?> m && m.get("id") != null) {
					quests.add(quest((Map<String, Object>) m, str(chapter.get("id")), chapterTitle, group));
				}
			}
		}
		return quests;
	}

	static List<Path> snbtFiles(Path dir) {
		List<Path> out = new ArrayList<>();
		if (!Files.isDirectory(dir)) {
			return out;
		}
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.snbt")) {
			for (Path p : stream) {
				out.add(p);
			}
		} catch (IOException e) {
			LOG.warn("квесты: не прочитать папку {}: {}", dir, e.toString());
		}
		Collections.sort(out);
		return out;
	}

	static Map<String, Object> read(Path path) throws IOException {
		byte[] raw = Files.readAllBytes(path);
		String text;
		try {
			text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
					.onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(raw)).toString();
		} catch (CharacterCodingException e) {
			text = new String(raw, Charset.forName("windows-1252"));
		}
		if (text.startsWith("﻿")) {
			text = text.substring(1);
		}
		return Snbt.parseCompound(text);
	}

	@SuppressWarnings("unchecked")
	private static Quest quest(Map<String, Object> raw, String chapterId, String chapter, String group) {
		List<Map<String, Object>> tasks = new ArrayList<>();
		for (Object t : list(raw.get("tasks"))) {
			if (t instanceof Map<?, ?> m) {
				tasks.add((Map<String, Object>) m);
			}
		}
		List<String> taskTexts = new ArrayList<>();
		List<String> taskIds = new ArrayList<>();
		for (Map<String, Object> t : tasks) {
			taskTexts.add(task(t));
			taskIds.add(str(t.get("id")));
		}
		String title = clean(str(raw.get("title")));
		if (title.isEmpty() && !tasks.isEmpty()) {
			title = defaultTitle(tasks.get(0));
		}
		if (title.isEmpty()) {
			title = str(raw.get("id"));
		}
		List<String> rewards = new ArrayList<>();
		for (Object r : list(raw.get("rewards"))) {
			if (r instanceof Map<?, ?> m) {
				String text = reward((Map<String, Object>) m);
				if (!text.isEmpty()) {
					rewards.add(text);
				}
			}
		}
		List<String> deps = new ArrayList<>();
		for (Object d : list(raw.get("dependencies"))) {
			deps.add(str(d));
		}
		int minDeps = raw.get("min_required_dependencies") instanceof Number n ? n.intValue() : 0;
		return new Quest(str(raw.get("id")), chapterId, chapter, group, title, clean(str(raw.get("subtitle"))),
				description(raw.get("description")), taskTexts, rewards, deps, minDeps, taskIds);
	}

	private static String description(Object lines) {
		if (!(lines instanceof List<?> list)) {
			return "";
		}
		List<String> out = new ArrayList<>();
		for (Object line : list) {
			if (!(line instanceof String)) {
				continue; // картинки, json-компоненты
			}
			String text = (String) line;
			if (text.contains("{@pagebreak}")) {
				break; // дальше обычно перевод того же текста на другие языки
			}
			text = clean(text);
			if (text.startsWith("{") || text.startsWith("[") || LANGUAGE_MARKER.matcher(text).matches()) {
				continue;
			}
			out.add(text);
		}
		String description = MANY_NEWLINES.matcher(String.join("\n", out)).replaceAll("\n\n").strip();
		return description.length() > MAX_DESCRIPTION ? description.substring(0, MAX_DESCRIPTION) : description;
	}

	private static String itemId(Object item) {
		if (item instanceof Map<?, ?> m) {
			if ("itemfilters:tag".equals(m.get("id"))) {
				return "#" + tagValue(m);
			}
			Object count = m.get("Count") != null ? m.get("Count") : m.get("count");
			String id = m.get("id") == null ? "?" : str(m.get("id"));
			return count instanceof Number n && n.doubleValue() != 1 && n.doubleValue() != 0 ? num(n) + "× " + id : id;
		}
		return str(item);
	}

	private static String tagValue(Map<?, ?> item) {
		Object tag = item.get("tag");
		return tag instanceof Map<?, ?> t && t.get("value") != null ? str(t.get("value")) : "?";
	}

	/** Как FTB: без явного названия квест называется по цели первой задачи (id потом заменится названием). */
	private static String defaultTitle(Map<String, Object> task) {
		String title = clean(str(task.get("title")));
		if (!title.isEmpty()) {
			return title;
		}
		Object item = task.get("item");
		if (item instanceof Map<?, ?> m) {
			item = "itemfilters:tag".equals(m.get("id")) ? "#" + tagValue(m) : m.get("id");
		}
		for (Object value : new Object[] {item, task.get("entity"), task.get("structure"), task.get("dimension"),
				task.get("biome")}) {
			if (value != null && !str(value).isEmpty()) {
				return str(value);
			}
		}
		return str(task.get("type"));
	}

	private static String task(Map<String, Object> task) {
		String kind = str(task.get("type"));
		String title = clean(str(task.get("title")));
		Object count = task.get("count") != null ? task.get("count") : task.get("value");
		String times = count instanceof Number n && n.doubleValue() != 1 && n.doubleValue() != 0 ? " ×" + num(n) : "";
		String what = switch (kind) {
			case "item" -> "принести/получить " + itemId(task.get("item")) + times;
			case "kill" -> "убить " + orQ(task.get("entity")) + times;
			case "advancement" -> "достижение " + orQ(task.get("advancement"));
			case "checkmark" -> "отметить галочкой (прочитать)";
			case "dimension" -> "попасть в измерение " + orQ(task.get("dimension"));
			case "biome" -> "найти биом " + orQ(task.get("biome"));
			case "structure" -> "найти структуру " + orQ(task.get("structure"));
			case "xp" -> "набрать опыт " + (count == null ? "" : num(count));
			case "observation" -> "посмотреть на " + orQ(task.get("to_observe"));
			default -> kind.isEmpty() ? "задача" : kind;
		};
		return title.isEmpty() ? what : title + " (" + what + ")";
	}

	private static String reward(Map<String, Object> reward) {
		String kind = str(reward.get("type"));
		if ("invisible".equals(reward.get("auto")) || kind.equals("command") || kind.equals("advancement")) {
			return "";
		}
		return switch (kind) {
			case "item" -> itemId(reward.get("item"));
			case "xp" -> num(reward.get("xp")) + " опыта";
			case "xp_levels" -> levels(reward.get("xp_levels"));
			case "loot", "random", "choice", "all_table" -> "награда из таблицы (" + kind + ")";
			default -> kind;
		};
	}

	// ---------- прогресс команд ----------

	public static List<Team> loadTeams(Path serverDir) {
		if (Waybound.present(serverDir)) {
			return Waybound.loadTeams(serverDir);
		}
		List<Team> teams = new ArrayList<>();
		for (Path path : snbtFiles(worldDir(serverDir).resolve("ftbquests"))) {
			Map<String, Object> data;
			try {
				data = read(path);
			} catch (IOException | RuntimeException e) {
				LOG.warn("квесты: не разобрать прогресс {}: {}", path.getFileName(), e.toString());
				continue;
			}
			Map<String, Long> completed = new LinkedHashMap<>();
			if (data.get("completed") instanceof Map<?, ?> m) {
				for (Map.Entry<?, ?> entry : m.entrySet()) {
					if (entry.getValue() instanceof Number n) {
						completed.put(str(entry.getKey()), n.longValue());
					}
				}
			}
			String stem = path.getFileName().toString().replaceFirst("\\.snbt$", "");
			teams.add(new Team(data.get("name") == null ? stem : str(data.get("name")), completed));
		}
		return teams;
	}

	/** Не выполненные квесты, у которых выполнены зависимости (как в FTB: все или min_required). */
	public static List<Quest> available(List<Quest> quests, Map<String, Long> completed) {
		List<Quest> out = new ArrayList<>();
		for (Quest quest : quests) {
			if (completed.containsKey(quest.id)) {
				continue;
			}
			int done = 0;
			for (String d : quest.dependencies) {
				if (completed.containsKey(d)) {
					done++;
				}
			}
			int need = quest.minDependencies > 0 ? quest.minDependencies : quest.dependencies.size();
			if (done >= Math.min(need, quest.dependencies.size())) {
				out.add(quest);
			}
		}
		return out;
	}

	/** Папка мира: level-name из server.properties (мод читает его сам, для ИИ файл закрыт), иначе world. */
	public static Path worldDir(Path serverDir) {
		Path properties = serverDir.resolve("server.properties");
		if (Files.isRegularFile(properties)) {
			try {
				for (String line : Files.readAllLines(properties, StandardCharsets.ISO_8859_1)) {
					if (line.startsWith("level-name=")) {
						String name = line.substring("level-name=".length()).strip();
						if (!name.isEmpty() && !name.contains("..")) {
							return serverDir.resolve(name);
						}
					}
				}
			} catch (IOException e) {
				LOG.warn("квесты: не прочитать server.properties: {}", e.toString());
			}
		}
		return serverDir.resolve("world");
	}

	/** «5 уровней опыта», «1 уровень опыта», «2 уровня опыта». */
	static String levels(Object count) {
		String n = num(count);
		long v;
		try {
			v = Math.abs((long) Double.parseDouble(n));
		} catch (NumberFormatException e) {
			return n + " уровней опыта";
		}
		long tens = v % 100;
		long ones = v % 10;
		String word = tens >= 11 && tens <= 14 ? "уровней" : ones == 1 ? "уровень" : ones >= 2 && ones <= 4 ? "уровня" : "уровней";
		return n + " " + word + " опыта";
	}

	// ---------- мелочи ----------

	static List<Object> list(Object value) {
		if (value instanceof List<?> l) {
			@SuppressWarnings("unchecked")
			List<Object> out = (List<Object>) l;
			return out;
		}
		return List.of();
	}

	static String str(Object value) {
		if (value == null) {
			return "";
		}
		if (value instanceof Number n) {
			return num(n);
		}
		if (value instanceof Boolean b) {
			return b ? "True" : "False";
		}
		return value.toString();
	}

	private static String orQ(Object value) {
		return value == null ? "?" : str(value);
	}

	/** Число как в Python: целое без дробной части, иначе кратко. */
	static String num(Object value) {
		if (value instanceof Double || value instanceof Float) {
			double d = ((Number) value).doubleValue();
			if (d == Math.rint(d) && Math.abs(d) < 1e15) {
				return String.format(Locale.ROOT, "%.1f", d);
			}
			return String.format(Locale.ROOT, "%s", d);
		}
		if (value instanceof Number n) {
			return Long.toString(n.longValue());
		}
		return value == null ? "" : value.toString();
	}
}
