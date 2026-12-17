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
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Индекс знаний о сборке в памяти из выгрузки мода {@code <сервер>/modpack-bridge/export} (предметы, теги,
 * рецепты, моды) и квестов FTB. Ответы — готовый текст для LLM с точными id, чтобы их можно было цитировать.
 * Пересобирается целиком за секунды; снимок данных заменяется атомарно, запросы потокобезопасны.
 */
public final class KnowledgeIndex {
	private static final Logger LOG = LoggerFactory.getLogger("modpack-bridge/knowledge");
	public static final String EXPORT_DIR = "modpack-bridge/export";
	public static final int MAX_ITEMS = 15;
	public static final int MAX_RECIPES = 8;
	public static final int MAX_TAG_PREVIEW = 3;
	public static final int MAX_QUESTS = 6;
	public static final int MAX_AVAILABLE = 15;
	private static final String GRID_SYMBOLS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
	private static final Pattern ID = Pattern.compile("^#?[a-z0-9_.-]+:[a-z0-9_./-]+$");
	private static final Pattern ID_IN_TEXT = Pattern.compile("(?<![#\\p{L}\\p{N}_])([a-z0-9_.-]+:[a-z0-9_./-]+)");

	public record Item(String id, String mod, String key, String nameEn, String nameRu) {
	}

	public record Recipe(String id, String type, String serializer, String result, int count, int width, int height,
			int time, double xp, JsonArray ingredients) {
	}

	public record Mod(String id, String name, String version) {
	}

	/** Неизменяемый снимок данных. */
	public static final class Data {
		final long exportedAt;
		final Map<String, Item> items = new LinkedHashMap<>();
		final Map<String, List<String>> tags = new TreeMap<>();
		final Map<String, List<String>> tagsByItem = new HashMap<>();
		final List<Recipe> recipes = new ArrayList<>();
		final Map<String, List<Recipe>> byResult = new HashMap<>();
		final Map<String, List<Recipe>> byInput = new HashMap<>();
		final List<Mod> mods = new ArrayList<>();
		final List<Quests.Quest> quests = new ArrayList<>();
		final Map<String, Quests.Quest> questsById = new HashMap<>();
		final List<Item> itemList = new ArrayList<>();
		final TextIndex itemIndex = new TextIndex(2.0, 5.0, 5.0);
		final TextIndex questIndex = new TextIndex(8.0, 2.0, 1.0, 1.0, 3.0, 1.0, 8.0, 2.0, 1.0);

		Data(long exportedAt) {
			this.exportedAt = exportedAt;
		}

		public int items() {
			return items.size();
		}

		public int recipes() {
			return recipes.size();
		}

		public int quests() {
			return quests.size();
		}
	}

	private final Path serverDir;
	private volatile Data data;

	public KnowledgeIndex(Path serverDir) {
		this.serverDir = serverDir;
	}

	public Path serverDir() {
		return serverDir;
	}

	public boolean available() {
		return data != null;
	}

	public Data data() {
		return data;
	}

	/** Время выгрузки из meta.json (мод пишет его последним); null — выгрузки нет. */
	public static Long exportStamp(Path serverDir) {
		try {
			JsonObject meta = readJson(serverDir.resolve(EXPORT_DIR).resolve("meta.json")).getAsJsonObject();
			return meta.get("exported_at").getAsLong();
		} catch (Exception e) {
			return null;
		}
	}

	/** Пересобрать индекс из выгрузки, если она новее уже загруженной. Долго (jar-файлы, сеть) — не в серверном потоке. */
	public boolean ensure() {
		Long stamp = exportStamp(serverDir);
		if (stamp == null) {
			return data != null;
		}
		Data current = data;
		if (current != null && current.exportedAt == stamp) {
			return true;
		}
		rebuild();
		return data != null;
	}

	/** Полная пересборка: выгрузка мода + русские названия из jar-файлов и ресурспаков + квесты. */
	public void rebuild() {
		long started = System.currentTimeMillis();
		Path exportDir = serverDir.resolve(EXPORT_DIR);
		try {
			String version = null;
			for (JsonElement m : readJson(exportDir.resolve("mods.json")).getAsJsonArray()) {
				JsonObject mod = m.getAsJsonObject();
				if ("minecraft".equals(string(mod, "id"))) {
					version = string(mod, "version");
				}
			}
			Map<String, String> names = LangNames.load(serverDir, version);
			Data built = build(exportDir, names, Quests.load(serverDir));
			this.data = built;
			long ru = built.items.values().stream().filter(i -> i.nameRu() != null).count();
			LOG.info("индекс: {} предметов ({} с русским названием), {} рецептов, {} тегов, {} квестов за {} с",
					built.items.size(), ru, built.recipes.size(), built.tags.size(), built.quests.size(),
					String.format(Locale.ROOT, "%.1f", (System.currentTimeMillis() - started) / 1000.0));
		} catch (Exception e) {
			LOG.error("индекс: не удалось построить: {}", e.toString());
		}
	}

	public static Data build(Path exportDir, Map<String, String> ruNames, List<Quests.Quest> quests) throws IOException {
		JsonObject meta = readJson(exportDir.resolve("meta.json")).getAsJsonObject();
		Data data = new Data(meta.has("exported_at") ? meta.get("exported_at").getAsLong() : 0);
		Map<String, String> ru = ruNames == null ? Map.of() : ruNames;

		for (Map.Entry<String, JsonElement> entry : readJson(exportDir.resolve("items.json")).getAsJsonObject().entrySet()) {
			String id = entry.getKey();
			JsonObject v = entry.getValue().getAsJsonObject();
			String key = string(v, "key");
			String name = string(v, "name");
			Item item = new Item(id, id.contains(":") ? id.substring(0, id.indexOf(':')) : id, key,
					name.isEmpty() ? id : name, key.isEmpty() ? null : ru.get(key));
			data.items.put(id, item);
			data.itemList.add(item);
			data.itemIndex.add(item.id(), item.nameEn(), item.nameRu() == null ? "" : item.nameRu());
		}
		data.itemIndex.seal();

		for (Map.Entry<String, JsonElement> entry : readJson(exportDir.resolve("tags.json")).getAsJsonObject().entrySet()) {
			List<String> members = new ArrayList<>();
			for (JsonElement e : entry.getValue().getAsJsonArray()) {
				members.add(e.getAsString());
			}
			members.sort(Comparator.naturalOrder());
			data.tags.put(entry.getKey(), List.copyOf(members));
			for (String member : members) {
				data.tagsByItem.computeIfAbsent(member, k -> new ArrayList<>()).add(entry.getKey());
			}
		}

		Map<String, Recipe> byId = new LinkedHashMap<>();
		for (JsonElement e : readJson(exportDir.resolve("recipes.json")).getAsJsonArray()) {
			JsonObject r = e.getAsJsonObject();
			JsonArray ingredients = r.has("ingredients") && r.get("ingredients").isJsonArray()
					? r.getAsJsonArray("ingredients") : new JsonArray();
			Recipe recipe = new Recipe(string(r, "id"), string(r, "type"), string(r, "serializer"),
					r.has("result") && !r.get("result").isJsonNull() ? r.get("result").getAsString() : null,
					integer(r, "count"), integer(r, "width"), integer(r, "height"), integer(r, "time"),
					r.has("xp") && !r.get("xp").isJsonNull() ? r.get("xp").getAsDouble() : 0, ingredients);
			byId.put(recipe.id(), recipe); // как INSERT OR REPLACE: последний с тем же id побеждает
		}
		data.recipes.addAll(byId.values());
		for (Recipe recipe : data.recipes) {
			if (recipe.result() != null) {
				data.byResult.computeIfAbsent(recipe.result(), k -> new ArrayList<>()).add(recipe);
			}
			Set<String> seen = new HashSet<>();
			for (JsonElement ingredient : recipe.ingredients()) {
				for (String key : ingredientKeys(ingredient)) {
					if (seen.add(key)) {
						data.byInput.computeIfAbsent(key, k -> new ArrayList<>()).add(recipe);
					}
				}
			}
		}
		Comparator<Recipe> order = Comparator.comparing(Recipe::type).thenComparing(Recipe::id);
		data.byResult.values().forEach(list -> list.sort(order));
		data.byInput.values().forEach(list -> list.sort(order));

		for (JsonElement e : readJson(exportDir.resolve("mods.json")).getAsJsonArray()) {
			JsonObject m = e.getAsJsonObject();
			data.mods.add(new Mod(string(m, "id"), string(m, "name"), string(m, "version")));
		}
		data.mods.sort(Comparator.comparing(Mod::name, String.CASE_INSENSITIVE_ORDER));

		if (quests != null) {
			for (Quests.Quest q : quests) {
				data.quests.add(q);
				data.questsById.put(q.id, q);
				data.questIndex.add(q.title, q.chapter, q.subtitle, q.description, String.join("\n", q.tasks),
						String.join("\n", q.rewards), q.titleEn, q.chapterEn, q.descriptionEn);
			}
		}
		data.questIndex.seal();
		return data;
	}

	static List<String> ingredientKeys(JsonElement ingredient) {
		if (ingredient == null || !ingredient.isJsonObject()) {
			return List.of();
		}
		JsonObject o = ingredient.getAsJsonObject();
		if (o.has("tag") && !o.get("tag").isJsonNull()) {
			return List.of("#" + o.get("tag").getAsString());
		}
		List<String> out = new ArrayList<>();
		if (o.has("items") && o.get("items").isJsonArray()) {
			for (JsonElement e : o.getAsJsonArray("items")) {
				if (e.isJsonPrimitive()) {
					out.add(e.getAsString());
				}
			}
		}
		return out;
	}

	private static final String NO_INDEX = "Индекс сборки ещё не построен (сервер не делал выгрузку). Ищи по файлам.";

	// ---------- предметы ----------

	public String findItem(String rawQuery) {
		Data d = data;
		if (d == null) {
			return NO_INDEX;
		}
		String query = rawQuery == null ? "" : rawQuery.strip();
		if (query.isEmpty()) {
			return "Пустой запрос.";
		}
		List<Item> rows = new ArrayList<>();
		String lower = query.toLowerCase(Locale.ROOT);
		if (ID.matcher(lower).matches()) {
			Item exact = d.items.get(lower.startsWith("#") ? lower.substring(1) : lower);
			if (exact != null) {
				rows.add(exact);
			}
		}
		if (rows.isEmpty()) {
			for (int doc : d.itemIndex.search(query, MAX_ITEMS)) {
				rows.add(d.itemList.get(doc));
			}
		}
		if (rows.isEmpty()) {
			for (Item item : d.itemList) {
				if (item.nameEn().toLowerCase(Locale.ROOT).contains(lower)
						|| (item.nameRu() != null && item.nameRu().toLowerCase(Locale.ROOT).contains(lower))
						|| item.id().contains(lower)) {
					rows.add(item);
					if (rows.size() >= MAX_ITEMS) {
						break;
					}
				}
			}
		}
		if (rows.isEmpty()) {
			return "Предметов по запросу «" + query + "» не найдено. Попробуй другое название (англ./рус.) или часть id.";
		}
		List<String> lines = new ArrayList<>();
		lines.add("Найдено " + rows.size() + ":");
		for (Item row : rows) {
			String ru = row.nameRu() != null ? " / " + row.nameRu() : "";
			int made = d.byResult.getOrDefault(row.id(), List.of()).size();
			lines.add("- " + row.nameEn() + ru + " — " + row.id() + " (рецептов получения: " + made + ")");
		}
		return String.join("\n", lines);
	}

	// ---------- рецепты ----------

	public String itemRecipes(String rawId, String mode, int rawLimit) {
		Data d = data;
		if (d == null) {
			return NO_INDEX;
		}
		String itemId = rawId == null ? "" : rawId.strip().toLowerCase(Locale.ROOT);
		int limit = Math.max(1, Math.min(rawLimit, 20));
		boolean use = "use".equals(mode);
		List<Recipe> rows;
		String title;
		if (use) {
			Set<Recipe> distinct = new LinkedHashSet<>(d.byInput.getOrDefault(itemId, List.of()));
			for (String tag : d.tagsByItem.getOrDefault(itemId, List.of())) {
				distinct.addAll(d.byInput.getOrDefault("#" + tag, List.of()));
			}
			rows = new ArrayList<>(distinct);
			rows.sort(Comparator.comparing(Recipe::type).thenComparing(Recipe::id));
			title = "Где используется " + name(d, itemId);
		} else {
			rows = d.byResult.getOrDefault(itemId, List.of());
			title = "Как получить " + name(d, itemId);
		}
		if (rows.isEmpty()) {
			if (!d.items.containsKey(itemId)) {
				return "Предмета " + itemId + " нет на сервере. Найди точный id через find_item.";
			}
			if (use) {
				return title + ": рецептов, где он ингредиент, нет.";
			}
			return title + ": рецептов крафта нет. Вероятно, добывается иначе (дроп, лут, торговля, квест) "
					+ "или создаётся механикой мода — поищи в квестах и в интернете.";
		}
		List<String> parts = new ArrayList<>();
		parts.add(title + " — рецептов: " + rows.size() + (rows.size() > limit ? ", показаны первые " + limit : ""));
		for (Recipe row : rows.subList(0, Math.min(limit, rows.size()))) {
			parts.add(formatRecipe(d, row));
		}
		return String.join("\n\n", parts);
	}

	public String tagItems(String rawTag) {
		Data d = data;
		if (d == null) {
			return NO_INDEX;
		}
		String tag = rawTag == null ? "" : rawTag.strip().toLowerCase(Locale.ROOT);
		while (tag.startsWith("#")) {
			tag = tag.substring(1);
		}
		List<String> items = d.tags.get(tag);
		if (items == null || items.isEmpty()) {
			return "Тега #" + tag + " нет.";
		}
		List<String> names = new ArrayList<>();
		for (String item : items.subList(0, Math.min(50, items.size()))) {
			names.add(name(d, item));
		}
		return "#" + tag + " (" + items.size() + "): " + String.join(", ", names);
	}

	public String mods(String rawQuery) {
		Data d = data;
		if (d == null) {
			return NO_INDEX;
		}
		String query = rawQuery == null ? "" : rawQuery.strip().toLowerCase(Locale.ROOT);
		List<Mod> rows = new ArrayList<>();
		for (Mod mod : d.mods) {
			if (mod.id().toLowerCase(Locale.ROOT).contains(query) || mod.name().toLowerCase(Locale.ROOT).contains(query)) {
				rows.add(mod);
			}
		}
		if (rows.isEmpty()) {
			return "Модов по запросу «" + rawQuery + "» не найдено.";
		}
		StringBuilder sb = new StringBuilder("Модов: ").append(rows.size());
		for (Mod mod : rows.subList(0, Math.min(80, rows.size()))) {
			sb.append("\n- ").append(mod.name()).append(" (").append(mod.id()).append(") ").append(mod.version());
		}
		return sb.toString();
	}

	// ---------- квесты ----------

	public String searchQuests(String query, int rawLimit) {
		Data d = data;
		if (d == null) {
			return NO_INDEX;
		}
		int limit = Math.max(1, Math.min(rawLimit, 10));
		List<Integer> docs = d.questIndex.search(query == null ? "" : query, limit);
		if (docs.isEmpty()) {
			return "Квестов по запросу «" + query + "» не найдено. Попробуй другие слова — по-русски или по-английски.";
		}
		List<String> parts = new ArrayList<>();
		for (int i = 0; i < docs.size(); i++) {
			parts.add(formatQuest(d, d.quests.get(docs.get(i)), i < 3));
		}
		return String.join("\n\n", parts);
	}

	public String teamProgress(String rawPlayer) {
		Data d = data;
		if (d == null) {
			return NO_INDEX;
		}
		List<Quests.Team> teams = Quests.loadTeams(serverDir);
		if (teams.isEmpty()) {
			return "Прогресса квестов на сервере ещё нет.";
		}
		String player = rawPlayer == null ? "" : rawPlayer.strip().toLowerCase(Locale.ROOT);
		List<Quests.Team> chosen = new ArrayList<>();
		if (!player.isEmpty()) {
			for (Quests.Team t : teams) {
				if (t.name().toLowerCase(Locale.ROOT).contains(player)) {
					chosen.add(t);
				}
			}
		}
		if (chosen.isEmpty()) {
			chosen = teams;
		}
		List<String> titles = new ArrayList<>();
		for (Quests.Quest q : d.quests) {
			titles.add(q.title);
		}
		Map<String, String> names = itemNames(d, titles);
		List<String> parts = new ArrayList<>();
		for (Quests.Team team : chosen) {
			Map<String, Long> completed = team.completed();
			List<Quests.Quest> done = new ArrayList<>();
			for (String id : completed.keySet()) {
				Quests.Quest q = d.questsById.get(id);
				if (q != null) {
					done.add(q);
				}
			}
			List<String> lines = new ArrayList<>();
			lines.add("Команда " + team.name() + ": выполнено квестов " + done.size() + " из " + d.quests.size());
			Map<String, int[]> chapters = new LinkedHashMap<>();
			for (Quests.Quest quest : d.quests) {
				int[] stat = chapters.computeIfAbsent(quest.chapter, k -> new int[2]);
				stat[1]++;
				if (completed.containsKey(quest.id)) {
					stat[0]++;
				}
			}
			List<String> started = new ArrayList<>();
			for (Map.Entry<String, int[]> e : chapters.entrySet()) {
				if (e.getValue()[0] > 0) {
					started.add(e.getKey() + " " + e.getValue()[0] + "/" + e.getValue()[1]);
				}
			}
			if (!started.isEmpty()) {
				lines.add("По главам: " + String.join("; ", started));
			}
			done.sort((a, b) -> Long.compare(completed.get(b.id), completed.get(a.id)));
			if (!done.isEmpty()) {
				List<String> recent = new ArrayList<>();
				for (Quests.Quest q : done.subList(0, Math.min(5, done.size()))) {
					recent.add(pretty(names, q.title) + " [" + q.chapter + "]");
				}
				lines.add("Последние выполненные: " + String.join("; ", recent));
			}
			List<Quests.Quest> openNow = Quests.available(d.quests, completed);
			// Сначала главы, где команда уже продвинулась: это и есть «что делать дальше».
			openNow.sort(Comparator.<Quests.Quest>comparingInt(q -> -chapters.get(q.chapter)[0])
					.thenComparing(q -> q.chapter));
			lines.add("Доступно сейчас (" + openNow.size() + "), первые " + MAX_AVAILABLE + ":");
			for (Quests.Quest q : openNow.subList(0, Math.min(MAX_AVAILABLE, openNow.size()))) {
				lines.add("- " + pretty(names, q.title) + " [" + q.chapter + "] (id " + q.id + ")");
			}
			parts.add(String.join("\n", lines));
		}
		if (!player.isEmpty() && chosen.size() == teams.size() && teams.size() > 1) {
			parts.add(0, "Команду игрока «" + player + "» не нашёл — показываю все.");
		}
		return String.join("\n\n", parts);
	}

	/** id предметов → «Название / Русское [id]» (для неизвестных — сам id). */
	public Map<String, String> names(Collection<String> ids) {
		Data d = data;
		Map<String, String> out = new HashMap<>();
		if (d == null) {
			return out;
		}
		for (String id : ids) {
			out.put(id, name(d, id));
		}
		return out;
	}

	private static Map<String, String> itemNames(Data d, Collection<String> texts) {
		Map<String, String> out = new HashMap<>();
		for (String text : texts) {
			Matcher m = ID_IN_TEXT.matcher(text);
			while (m.find()) {
				out.computeIfAbsent(m.group(1), id -> name(d, id));
			}
		}
		return out;
	}

	private static String pretty(Map<String, String> names, String text) {
		Matcher m = ID_IN_TEXT.matcher(text);
		StringBuilder sb = new StringBuilder();
		while (m.find()) {
			m.appendReplacement(sb, Matcher.quoteReplacement(names.getOrDefault(m.group(1), m.group(1))));
		}
		m.appendTail(sb);
		return sb.toString();
	}

	private static String formatQuest(Data d, Quests.Quest q, boolean full) {
		String tasks = String.join("\n", q.tasks);
		String rewards = String.join("\n", q.rewards);
		Map<String, String> names = itemNames(d, List.of(q.title, tasks, rewards));
		String title = pretty(names, q.title);
		String original = !q.titleEn.isEmpty() && !q.titleEn.equals(q.title) ? " (англ. «" + q.titleEn + "»)" : "";
		List<String> lines = new ArrayList<>();
		lines.add("Квест «" + title + "»" + original + " — глава " + q.chapter + (q.group.isEmpty() ? "" : " (" + q.group + ")"));
		if (!q.subtitle.isEmpty()) {
			lines.add("  " + q.subtitle);
		}
		if (!tasks.isEmpty()) {
			lines.add("  Задачи: " + String.join("; ", pretty(names, tasks).split("\n")));
		}
		if (!rewards.isEmpty()) {
			lines.add("  Награды: " + String.join("; ", pretty(names, rewards).split("\n")));
		}
		if (!q.dependencies.isEmpty()) {
			List<String> titles = new ArrayList<>();
			for (String dep : q.dependencies) {
				Quests.Quest other = d.questsById.get(dep);
				if (other != null) {
					titles.add(other.title);
				}
			}
			lines.add("  Требует: " + String.join("; ", titles));
		}
		if (!q.description.isEmpty()) {
			String text = full || q.description.length() <= 200 ? q.description : q.description.substring(0, 200) + "…";
			lines.add("  Описание: " + text.replace("\n", " / "));
		}
		return String.join("\n", lines);
	}

	// ---------- форматирование ----------

	static String name(Data d, String itemId) {
		Item item = d.items.get(itemId);
		if (item == null) {
			return itemId;
		}
		String ru = item.nameRu() != null ? " / " + item.nameRu() : "";
		return item.nameEn() + ru + " [" + itemId + "]";
	}

	private static String ingredient(Data d, JsonObject ingredient) {
		if (ingredient.has("tag") && !ingredient.get("tag").isJsonNull()) {
			String tag = ingredient.get("tag").getAsString();
			List<String> members = d.tags.getOrDefault(tag, List.of());
			if (members.isEmpty()) {
				return "#" + tag + " (пустой тег)";
			}
			List<String> preview = new ArrayList<>();
			for (String m : members.subList(0, Math.min(MAX_TAG_PREVIEW, members.size()))) {
				preview.add(name(d, m));
			}
			String more = members.size() > MAX_TAG_PREVIEW ? " и ещё " + (members.size() - MAX_TAG_PREVIEW) : "";
			return "любой из #" + tag + ": " + String.join(", ", preview) + more;
		}
		List<String> items = new ArrayList<>();
		if (ingredient.has("items") && ingredient.get("items").isJsonArray()) {
			for (JsonElement e : ingredient.getAsJsonArray("items")) {
				items.add(e.getAsString());
			}
		}
		if (items.size() == 1) {
			return name(d, items.get(0));
		}
		List<String> names = new ArrayList<>();
		for (String i : items.subList(0, Math.min(MAX_TAG_PREVIEW, items.size()))) {
			names.add(name(d, i));
		}
		return "любой из: " + String.join(", ", names);
	}

	private static boolean present(JsonElement ingredient) {
		return ingredient != null && ingredient.isJsonObject() && ingredient.getAsJsonObject().size() > 0;
	}

	private static String formatRecipe(Data d, Recipe row) {
		JsonArray ingredients = row.ingredients();
		String result = row.result() != null
				? (row.count() > 0 ? row.count() : 1) + "× " + name(d, row.result()) : "результат зависит от входа";
		List<String> lines = new ArrayList<>();
		lines.add("• " + row.type() + " (" + row.id() + ") → " + result);
		boolean any = false;
		for (JsonElement e : ingredients) {
			any |= present(e);
		}
		if (!any) {
			lines.add("  ингредиенты не раскрываются игрой (особый рецепт мода) — уточни в вики мода");
		} else if (row.width() > 0 && row.height() > 0) {
			lines.addAll(grid(d, ingredients, row.width(), row.height()));
		} else {
			Map<String, Integer> counts = new LinkedHashMap<>();
			for (JsonElement e : ingredients) {
				if (present(e)) {
					counts.merge(ingredient(d, e.getAsJsonObject()), 1, Integer::sum);
				}
			}
			for (Map.Entry<String, Integer> e : counts.entrySet()) {
				lines.add("  " + e.getValue() + "× " + e.getKey());
			}
		}
		if (row.time() > 0) {
			String xp = row.xp() != 0 ? ", опыт " + g(row.xp()) : "";
			lines.add("  время " + g(row.time() / 20.0) + " с" + xp);
		}
		return String.join("\n", lines);
	}

	private static List<String> grid(Data d, JsonArray ingredients, int width, int height) {
		Map<String, String> symbols = new LinkedHashMap<>();
		Map<String, JsonObject> byKey = new LinkedHashMap<>();
		List<String> rows = new ArrayList<>();
		for (int y = 0; y < height; y++) {
			List<String> cells = new ArrayList<>();
			for (int x = 0; x < width; x++) {
				int i = y * width + x;
				JsonElement ingredient = i < ingredients.size() ? ingredients.get(i) : null;
				if (!present(ingredient)) {
					cells.add(".");
					continue;
				}
				String key = canonical(ingredient.getAsJsonObject());
				symbols.computeIfAbsent(key, k -> String.valueOf(GRID_SYMBOLS.charAt(symbols.size() % GRID_SYMBOLS.length())));
				byKey.putIfAbsent(key, ingredient.getAsJsonObject());
				cells.add(symbols.get(key));
			}
			rows.add("    " + String.join(" ", cells));
		}
		List<String> out = new ArrayList<>();
		out.add("  сетка " + width + "×" + height + ":");
		out.addAll(rows);
		for (Map.Entry<String, String> e : symbols.entrySet()) {
			out.add("  " + e.getValue() + " = " + ingredient(d, byKey.get(e.getKey())));
		}
		return out;
	}

	/** Устойчивый ключ ингредиента (как json.dumps(sort_keys=True)). */
	private static String canonical(JsonElement element) {
		if (element == null || element.isJsonNull()) {
			return "null";
		}
		if (element.isJsonObject()) {
			TreeMap<String, JsonElement> sorted = new TreeMap<>();
			element.getAsJsonObject().entrySet().forEach(e -> sorted.put(e.getKey(), e.getValue()));
			StringBuilder sb = new StringBuilder("{");
			for (Map.Entry<String, JsonElement> e : sorted.entrySet()) {
				if (sb.length() > 1) {
					sb.append(',');
				}
				sb.append('"').append(e.getKey()).append("\":").append(canonical(e.getValue()));
			}
			return sb.append('}').toString();
		}
		if (element.isJsonArray()) {
			StringBuilder sb = new StringBuilder("[");
			for (JsonElement e : element.getAsJsonArray()) {
				if (sb.length() > 1) {
					sb.append(',');
				}
				sb.append(canonical(e));
			}
			return sb.append(']').toString();
		}
		return element.toString();
	}

	/** Число как Python {@code :g}: без лишних нулей. */
	static String g(double value) {
		if (value == Math.rint(value) && Math.abs(value) < 1e15) {
			return Long.toString((long) value);
		}
		String s = String.format(Locale.ROOT, "%.6g", value);
		if (s.contains("e") || s.contains("E")) {
			return s;
		}
		s = s.replaceAll("0+$", "");
		return s.endsWith(".") ? s.substring(0, s.length() - 1) : s;
	}

	private static String string(JsonObject o, String key) {
		return o.has(key) && !o.get(key).isJsonNull() && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
	}

	private static int integer(JsonObject o, String key) {
		return o.has(key) && !o.get(key).isJsonNull() && o.get(key).isJsonPrimitive() ? o.get(key).getAsInt() : 0;
	}

	static JsonElement readJson(Path path) throws IOException {
		return JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8));
	}
}
