package dev.modpack.bridge.knowledge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Квесты мода Waybound [Quests &amp; Story] (с Better MC v65 он заменил FTB Quests).
 * Книга — JSON: стартовая в config/waybound/quests/pack.json, живая копия мира — в world/data/waybound.dat
 * (NBT: data.definition). Главы лежат в массиве types, зависимости — в prerequisites, прогресс партий —
 * в том же .dat: data.progress сопоставляет партию с ключом сжатого JSON-блоба с состоянием квестов.
 */
public final class Waybound {
	private static final Logger LOG = LoggerFactory.getLogger("modpack-bridge/waybound");
	public static final String PACK_FILE = "config/waybound/quests/pack.json";
	public static final String WORLD_DATA = "data/waybound.dat";
	/** Английский оригинал книги, если pack.json на сервере переведён. */
	public static final String ORIGINAL_FILE = "modpack-bridge/quests-original/waybound/pack.json";
	/** Так называет резервную копию оригинала русский перевод BMC4; подхватываем и её. */
	public static final String BACKUP_FILE = "config/waybound_backup_en_us/pack.json";

	private Waybound() {
	}

	/** На сервере стоит Waybound (есть стартовая книга или данные мира). */
	public static boolean present(Path serverDir) {
		return Files.isRegularFile(serverDir.resolve(PACK_FILE))
				|| Files.isRegularFile(Quests.worldDir(serverDir).resolve(WORLD_DATA));
	}

	public static boolean hasOriginal(Path serverDir) {
		return Files.isRegularFile(serverDir.resolve(ORIGINAL_FILE)) || Files.isRegularFile(serverDir.resolve(BACKUP_FILE));
	}

	/** Квесты активной книги; к переведённым добавляет английские оригиналы, если они есть. */
	public static List<Quests.Quest> load(Path serverDir) {
		JsonObject book = activeBook(serverDir);
		if (book == null) {
			return List.of();
		}
		List<Quests.Quest> quests = parse(book);
		for (String candidate : new String[] {ORIGINAL_FILE, BACKUP_FILE}) {
			Path file = serverDir.resolve(candidate);
			if (!Files.isRegularFile(file)) {
				continue;
			}
			try {
				Map<String, Quests.Quest> originals = new HashMap<>();
				for (Quests.Quest q : parse(readJson(Files.readAllBytes(file)))) {
					originals.put(q.id, q);
				}
				for (Quests.Quest quest : quests) {
					Quests.Quest original = originals.get(quest.id);
					if (original != null) {
						quest.titleEn = original.title;
						quest.chapterEn = original.chapter;
						quest.descriptionEn = original.description;
					}
				}
			} catch (IOException | RuntimeException e) {
				LOG.warn("waybound: не разобрать оригинал {}: {}", candidate, e.toString());
			}
			break;
		}
		return quests;
	}

	/** Живая книга мира, иначе стартовая из config. */
	static JsonObject activeBook(Path serverDir) {
		Path data = Quests.worldDir(serverDir).resolve(WORLD_DATA);
		if (Files.isRegularFile(data)) {
			try {
				Map<String, Object> root = dataSection(Nbt.read(data));
				if (root.get("definition") instanceof byte[] bytes) {
					return readJson(bytes);
				}
			} catch (IOException | RuntimeException e) {
				LOG.warn("waybound: не прочитать книгу из {}: {}", data, e.toString());
			}
		}
		Path pack = serverDir.resolve(PACK_FILE);
		if (Files.isRegularFile(pack)) {
			try {
				return readJson(Files.readAllBytes(pack));
			} catch (IOException | RuntimeException e) {
				LOG.warn("waybound: не разобрать {}: {}", pack, e.toString());
			}
		}
		return null;
	}

	static JsonObject readJson(byte[] raw) throws IOException {
		String text = new String(Nbt.gunzipIfNeeded(raw), StandardCharsets.UTF_8);
		if (text.startsWith("﻿")) {
			text = text.substring(1);
		}
		return JsonParser.parseString(text).getAsJsonObject();
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> dataSection(Map<String, Object> root) {
		return root.get("data") instanceof Map<?, ?> m ? (Map<String, Object>) m : root;
	}

	// ---------- книга ----------

	public static List<Quests.Quest> parse(JsonObject book) {
		Map<String, String[]> chapters = new HashMap<>(); // id → {название, группа}
		for (String key : new String[] {"types", "chapters"}) {
			for (JsonElement e : array(book, key)) {
				if (!e.isJsonObject()) {
					continue;
				}
				JsonObject chapter = e.getAsJsonObject();
				String group = chapter.has("chapter_group") && chapter.get("chapter_group").isJsonObject()
						? Quests.clean(str(chapter.getAsJsonObject("chapter_group"), "title")) : "";
				chapters.put(str(chapter, "id"), new String[] {Quests.clean(str(chapter, "title")), group});
			}
		}
		List<Quests.Quest> quests = new ArrayList<>();
		for (JsonElement e : array(book, "quests")) {
			if (e.isJsonObject() && e.getAsJsonObject().has("id")) {
				quests.add(quest(e.getAsJsonObject(), chapters));
			}
		}
		return quests;
	}

	private static Quests.Quest quest(JsonObject raw, Map<String, String[]> chapters) {
		String chapterId = str(raw, "type");
		if (chapterId.isEmpty()) {
			chapterId = str(raw, "chapter");
		}
		String[] chapter = chapters.getOrDefault(chapterId, new String[] {chapterId, ""});
		List<String> tasks = new ArrayList<>();
		List<String> taskIds = new ArrayList<>();
		JsonObject firstObjective = null;
		for (JsonElement e : array(raw, "objectives")) {
			if (!e.isJsonObject()) {
				continue;
			}
			JsonObject objective = e.getAsJsonObject();
			if (firstObjective == null) {
				firstObjective = objective;
			}
			tasks.add(objective(objective));
			taskIds.add(str(objective, "id"));
		}
		List<String> rewards = new ArrayList<>();
		for (JsonElement e : array(raw, "rewards")) {
			if (e.isJsonObject()) {
				String text = reward(e.getAsJsonObject());
				if (!text.isEmpty()) {
					rewards.add(text);
				}
			}
		}
		List<String> deps = new ArrayList<>();
		int minDeps = 0;
		if (raw.has("prerequisites") && raw.get("prerequisites").isJsonObject()) {
			JsonObject prerequisites = raw.getAsJsonObject("prerequisites");
			for (JsonElement e : array(prerequisites, "quests")) {
				if (e.isJsonPrimitive()) {
					deps.add(e.getAsString());
				} else if (e.isJsonObject()) {
					deps.add(str(e.getAsJsonObject(), "id"));
				}
			}
			if ("any".equals(str(prerequisites, "mode")) && deps.size() > 1) {
				minDeps = 1;
			}
		}
		String title = Quests.clean(str(raw, "title"));
		if (title.isEmpty() && firstObjective != null) {
			title = defaultTitle(firstObjective);
		}
		if (title.isEmpty()) {
			title = str(raw, "id");
		}
		String description = Quests.clean(str(raw, "description")).replaceAll("\n{3,}", "\n\n");
		if (description.length() > Quests.MAX_DESCRIPTION) {
			description = description.substring(0, Quests.MAX_DESCRIPTION);
		}
		return new Quests.Quest(str(raw, "id"), chapterId, chapter[0], chapter[1], title,
				Quests.clean(str(raw, "subtitle")), description, tasks, rewards, deps, minDeps, taskIds);
	}

	private static String defaultTitle(JsonObject objective) {
		String label = Quests.clean(str(objective, "label"));
		if (!label.isEmpty()) {
			return label;
		}
		JsonObject data = data(objective);
		for (String key : new String[] {"item", "tag", "entity", "structure", "dimension", "biome", "advancement"}) {
			String value = str(data, key);
			if (!value.isEmpty()) {
				return key.equals("tag") ? "#" + value : value;
			}
		}
		return kind(objective);
	}

	private static String objective(JsonObject objective) {
		String kind = kind(objective);
		JsonObject data = data(objective);
		String times = times(data, "count");
		String what = switch (kind) {
			case "checkmark" -> "отметить галочкой (прочитать)";
			case "have", "item", "collect", "submit", "consume" -> "принести/получить " + orQ(data, "item") + times;
			case "craft" -> "скрафтить " + orQ(data, "item") + times;
			case "item_tag" -> "принести/получить #" + orQ(data, "tag") + times;
			case "kill" -> "убить " + orQ(data, "entity") + times;
			case "advancement" -> "достижение " + orQ(data, "advancement");
			case "dimension" -> "попасть в измерение " + orQ(data, "dimension");
			case "biome" -> "найти биом " + orQ(data, "biome");
			case "structure" -> "найти структуру " + orQ(data, "structure");
			case "location" -> "добраться до места" + (data.has("dimension") ? " в " + str(data, "dimension") : "");
			case "xp", "levels" -> "набрать опыт " + str(data, data.has("levels") ? "levels" : "count");
			case "observation_entity", "observation_block", "observation" -> "посмотреть на " + observed(data);
			default -> kind.isEmpty() ? "задача" : kind.replace('_', ' ');
		};
		String label = Quests.clean(str(objective, "label"));
		return label.isEmpty() ? what : label + " (" + what + ")";
	}

	private static String observed(JsonObject data) {
		if (data.has("observation_rule") && data.get("observation_rule").isJsonObject()) {
			String target = str(data.getAsJsonObject("observation_rule"), "target");
			if (!target.isEmpty()) {
				return target;
			}
		}
		for (String key : new String[] {"entity", "block", "target"}) {
			if (data.has(key)) {
				return str(data, key);
			}
		}
		return "?";
	}

	private static String reward(JsonObject reward) {
		String kind = kind(reward);
		JsonObject data = data(reward);
		return switch (kind) {
			case "item" -> item(data);
			case "levels", "xp_levels" -> Quests.levels(data.has("levels") ? data.get("levels").getAsNumber() : 0);
			case "xp" -> str(data, data.has("xp") ? "xp" : "count") + " опыта";
			case "loot_table", "table", "random", "choice" -> lootTable(data, kind);
			case "command", "advancement", "signal" -> "";
			default -> kind.replace('_', ' ');
		};
	}

	private static String lootTable(JsonObject data, String kind) {
		String title = Quests.clean(str(data, "title"));
		List<String> entries = new ArrayList<>();
		for (JsonElement e : array(data, "entries")) {
			if (!e.isJsonObject()) {
				continue;
			}
			JsonObject entry = e.getAsJsonObject();
			JsonObject inner = entry.has("reward") && entry.get("reward").isJsonObject() ? entry.getAsJsonObject("reward") : entry;
			String text = reward(inner);
			if (!text.isEmpty() && entries.size() < 8) {
				entries.add(text);
			}
		}
		String mode = "choice".equals(str(data, "mode")) || kind.equals("choice") ? "на выбор" : "случайная";
		String head = title.isEmpty() ? mode + " награда из таблицы" : mode + " награда «" + title + "»";
		return entries.isEmpty() ? head : head + ": " + String.join(", ", entries);
	}

	private static String item(JsonObject data) {
		String id = orQ(data, "item");
		return times(data, "count").isEmpty() ? id : times(data, "count").substring(2) + "× " + id;
	}

	/** " ×N" при count, отличном от 1. */
	private static String times(JsonObject data, String key) {
		if (!data.has(key) || !data.get(key).isJsonPrimitive()) {
			return "";
		}
		double n = data.get(key).getAsDouble();
		return n != 1 && n != 0 ? " ×" + Quests.num(n == Math.rint(n) ? (Object) (long) n : (Object) n) : "";
	}

	private static String kind(JsonObject node) {
		String type = str(node, "type");
		if (type.isEmpty()) {
			type = str(node, "kind");
		}
		int colon = type.indexOf(':');
		return colon >= 0 ? type.substring(colon + 1).toLowerCase(Locale.ROOT) : type.toLowerCase(Locale.ROOT);
	}

	private static JsonObject data(JsonObject node) {
		return node.has("data") && node.get("data").isJsonObject() ? node.getAsJsonObject("data") : node;
	}

	// ---------- прогресс ----------

	/** Партии (команды) с выполненными квестами; одиночки называются именем игрока из usercache.json. */
	public static List<Quests.Team> loadTeams(Path serverDir) {
		Path data = Quests.worldDir(serverDir).resolve(WORLD_DATA);
		if (!Files.isRegularFile(data)) {
			return List.of();
		}
		Map<String, Object> root;
		try {
			root = dataSection(Nbt.read(data));
		} catch (IOException | RuntimeException e) {
			LOG.warn("waybound: не прочитать прогресс {}: {}", data, e.toString());
			return List.of();
		}
		JsonObject index = jsonOrEmpty(root.get("progress"));
		JsonObject parties = jsonOrEmpty(root.get("parties"));
		Map<String, String> players = playerNames(serverDir);
		Map<String, Map<String, Long>> byParty = new LinkedHashMap<>();
		for (Map.Entry<String, JsonElement> e : index.entrySet()) {
			if (!e.getValue().isJsonPrimitive()) {
				continue;
			}
			JsonObject blob = jsonOrEmpty(root.get(e.getValue().getAsString()));
			JsonObject state = blob.has(e.getKey()) && blob.get(e.getKey()).isJsonObject()
					? blob.getAsJsonObject(e.getKey()) : blob;
			Map<String, Long> completed = byParty.computeIfAbsent(e.getKey(), k -> new LinkedHashMap<>());
			for (Map.Entry<String, JsonElement> q : state.entrySet()) {
				if (!q.getValue().isJsonObject()) {
					continue;
				}
				JsonObject progress = q.getValue().getAsJsonObject();
				boolean complete = progress.has("complete") && progress.get("complete").getAsBoolean();
				if (complete) {
					long at = progress.has("completed_at") ? progress.get("completed_at").getAsLong() : 0L;
					completed.put(q.getKey(), at);
				}
			}
		}
		List<Quests.Team> teams = new ArrayList<>();
		for (Map.Entry<String, Map<String, Long>> e : byParty.entrySet()) {
			teams.add(new Quests.Team(partyName(e.getKey(), parties, players), e.getValue()));
		}
		return teams;
	}

	private static String partyName(String key, JsonObject parties, Map<String, String> players) {
		int colon = key.indexOf(':');
		String kind = colon >= 0 ? key.substring(0, colon) : "";
		String id = colon >= 0 ? key.substring(colon + 1) : key;
		if (kind.equals("solo")) {
			return players.getOrDefault(id.toLowerCase(Locale.ROOT), id.length() > 8 ? id.substring(0, 8) : id);
		}
		if (parties.has(id) && parties.get(id).isJsonObject()) {
			JsonObject party = parties.getAsJsonObject(id);
			for (String field : new String[] {"name", "title", "display_name"}) {
				String name = Quests.clean(str(party, field));
				if (!name.isEmpty()) {
					return name;
				}
			}
			List<String> members = new ArrayList<>();
			for (JsonElement m : array(party, "members")) {
				String uuid = m.isJsonPrimitive() ? m.getAsString() : m.isJsonObject() ? str(m.getAsJsonObject(), "uuid") : "";
				String name = players.get(uuid.toLowerCase(Locale.ROOT));
				if (name != null) {
					members.add(name);
				}
			}
			if (!members.isEmpty()) {
				return "партия " + String.join(", ", members);
			}
		}
		return kind.isEmpty() ? key : kind + " " + (id.length() > 8 ? id.substring(0, 8) : id);
	}

	/** usercache.json сервера: uuid (строчными) → ник. Мод читает его сам; для ИИ файл закрыт. */
	static Map<String, String> playerNames(Path serverDir) {
		Map<String, String> names = new HashMap<>();
		Path cache = serverDir.resolve("usercache.json");
		if (!Files.isRegularFile(cache)) {
			return names;
		}
		try {
			JsonElement parsed = JsonParser.parseString(Files.readString(cache, StandardCharsets.UTF_8));
			if (parsed.isJsonArray()) {
				for (JsonElement e : parsed.getAsJsonArray()) {
					if (e.isJsonObject()) {
						JsonObject entry = e.getAsJsonObject();
						names.put(str(entry, "uuid").toLowerCase(Locale.ROOT), str(entry, "name"));
					}
				}
			}
		} catch (IOException | RuntimeException e) {
			LOG.warn("waybound: не разобрать usercache.json: {}", e.toString());
		}
		return names;
	}

	private static JsonObject jsonOrEmpty(Object bytes) {
		if (!(bytes instanceof byte[] raw)) {
			return new JsonObject();
		}
		try {
			JsonObject parsed = readJson(raw);
			return parsed == null ? new JsonObject() : parsed;
		} catch (IOException | RuntimeException e) {
			LOG.warn("waybound: не разобрать блок прогресса: {}", e.toString());
			return new JsonObject();
		}
	}

	// ---------- мелочи ----------

	private static JsonArray array(JsonObject node, String key) {
		return node != null && node.has(key) && node.get(key).isJsonArray() ? node.getAsJsonArray(key) : new JsonArray();
	}

	private static String str(JsonObject node, String key) {
		if (node == null || !node.has(key)) {
			return "";
		}
		JsonElement value = node.get(key);
		if (value.isJsonPrimitive()) {
			if (value.getAsJsonPrimitive().isNumber()) {
				return Quests.num(value.getAsJsonPrimitive().getAsNumber() instanceof Double
						|| value.getAsString().contains(".") ? (Object) value.getAsDouble() : (Object) value.getAsLong());
			}
			return value.getAsString();
		}
		return "";
	}

	private static String orQ(JsonObject node, String key) {
		String value = str(node, key);
		return value.isEmpty() ? "?" : value;
	}
}
