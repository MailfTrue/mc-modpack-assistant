package dev.modpack.bridge.knowledge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Текст для модели из живых данных сервера (инвентарь, ME-сеть, хранилища рядом). */
public final class LiveFormat {
	public static final Map<String, String> ARMOR_NAMES =
			Map.of("head", "голова", "chest", "грудь", "legs", "ноги", "feet", "ступни");
	/** Отсеки контейнеров (ключи NBT): Traveler's Backpack и общие. */
	public static final Map<String, String> SECTION_NAMES = Map.of(
			"items", "внутри",
			"Inventory", "хранилище",
			"ToolsInventory", "инструменты",
			"CraftingInventory", "сетка крафта");
	public static final int MAX_ME_LINES = 30;
	public static final int MAX_CONTAINER_LINES = 20;

	private LiveFormat() {
	}

	/** Все id предметов инвентаря, включая содержимое рюкзаков и шалкеров. */
	public static Set<String> inventoryIds(JsonObject data) {
		Set<String> ids = new TreeSet<>();
		collectIds(allItems(data), ids);
		return ids;
	}

	private static List<JsonObject> allItems(JsonObject data) {
		List<JsonObject> items = new ArrayList<>();
		if (data.has("armor") && data.get("armor").isJsonObject()) {
			data.getAsJsonObject("armor").entrySet().forEach(e -> {
				if (e.getValue().isJsonObject()) {
					items.add(e.getValue().getAsJsonObject());
				}
			});
		}
		if (data.has("off_hand") && data.get("off_hand").isJsonObject()) {
			items.add(data.getAsJsonObject("off_hand"));
		}
		for (String key : List.of("hotbar", "main", "ender_chest")) {
			items.addAll(objects(data.get(key)));
		}
		for (JsonObject slot : objects(data.get("accessories"))) {
			items.addAll(objects(slot.get("items")));
			items.addAll(objects(slot.get("cosmetic")));
		}
		if (data.has("worn_backpack") && data.get("worn_backpack").isJsonObject()) {
			items.add(data.getAsJsonObject("worn_backpack"));
		}
		return items;
	}

	private static void collectIds(List<JsonObject> items, Set<String> ids) {
		for (JsonObject item : items) {
			if (item.has("id")) {
				ids.add(item.get("id").getAsString());
			}
			if (item.has("contents") && item.get("contents").isJsonObject()) {
				for (Map.Entry<String, JsonElement> section : item.getAsJsonObject("contents").entrySet()) {
					collectIds(objects(section.getValue()), ids);
				}
			}
		}
	}

	static List<JsonObject> objects(JsonElement array) {
		List<JsonObject> out = new ArrayList<>();
		if (array != null && array.isJsonArray()) {
			for (JsonElement e : array.getAsJsonArray()) {
				if (e.isJsonObject()) {
					out.add(e.getAsJsonObject());
				}
			}
		}
		return out;
	}

	public static String formatInventory(JsonObject data, Map<String, String> names) {
		List<String> lines = new ArrayList<>();
		lines.add("Инвентарь " + str(data, "player", "?") + ":");
		JsonObject armor = data.has("armor") && data.get("armor").isJsonObject() ? data.getAsJsonObject("armor") : null;
		if (armor != null && armor.size() > 0) {
			List<String> parts = new ArrayList<>();
			for (Map.Entry<String, JsonElement> e : armor.entrySet()) {
				parts.add(ARMOR_NAMES.getOrDefault(e.getKey(), e.getKey()) + " — " + item(e.getValue().getAsJsonObject(), names));
			}
			lines.add("Броня: " + String.join("; ", parts));
		} else {
			lines.add("Броня: нет");
		}
		List<JsonObject> hotbar = objects(data.get("hotbar"));
		Integer selected = data.has("selected_hotbar_slot") && data.get("selected_hotbar_slot").isJsonPrimitive()
				? data.get("selected_hotbar_slot").getAsInt() : null;
		JsonObject inHand = null;
		for (JsonObject h : hotbar) {
			if (selected != null && h.has("slot") && h.get("slot").getAsInt() == selected) {
				inHand = h;
				break;
			}
		}
		lines.add("В руке: " + (inHand != null ? item(inHand, names) : "пусто"));
		if (data.has("off_hand") && data.get("off_hand").isJsonObject()) {
			lines.add("Во второй руке: " + item(data.getAsJsonObject("off_hand"), names));
		}
		if (data.has("accessories") && data.get("accessories").isJsonArray()) {
			List<String> parts = new ArrayList<>();
			for (JsonObject slot : objects(data.get("accessories"))) {
				List<String> worn = new ArrayList<>();
				for (JsonObject i : objects(slot.get("items"))) {
					worn.add(item(i, names));
				}
				String text = worn.isEmpty() ? "пусто" : String.join(", ", worn);
				List<JsonObject> cosmetic = objects(slot.get("cosmetic"));
				if (!cosmetic.isEmpty()) {
					List<String> c = new ArrayList<>();
					for (JsonObject i : cosmetic) {
						c.add(item(i, names));
					}
					text += " (внешний вид: " + String.join(", ", c) + ")";
				}
				parts.add(str(slot, "slot", "?") + " — " + text);
			}
			lines.add("Аксессуары: " + (parts.isEmpty() ? "ничего не надето" : String.join("; ", parts)));
		}
		if (data.has("worn_backpack") && data.get("worn_backpack").isJsonObject()) {
			lines.add("Рюкзак на спине: " + item(data.getAsJsonObject("worn_backpack"), names));
		}
		if (!hotbar.isEmpty()) {
			List<String> parts = new ArrayList<>();
			for (JsonObject h : hotbar) {
				parts.add(str(h, "slot", "?") + ": " + item(h, names));
			}
			lines.add("Хотбар: " + String.join("; ", parts));
		}
		for (String[] section : new String[][] {{"main", "Инвентарь"}, {"ender_chest", "Эндер-сундук"}}) {
			List<JsonObject> entries = objects(data.get(section[0]));
			List<String> parts = new ArrayList<>();
			for (JsonObject e : entries) {
				parts.add(item(e, names));
			}
			lines.add(section[1] + ": " + (parts.isEmpty() ? "пусто" : String.join("; ", parts)));
		}
		return String.join("\n", lines);
	}

	private static String item(JsonObject entry, Map<String, String> names) {
		String id = str(entry, "id", "?");
		String text = names.get(id);
		if (text == null) {
			text = str(entry, "name", id) + " [" + id + "]";
		}
		int count = entry.has("count") && entry.get("count").isJsonPrimitive() ? entry.get("count").getAsInt() : 1;
		if (count != 1) {
			text = count + "× " + text;
		}
		List<String> extras = new ArrayList<>();
		if (entry.has("enchantments") && entry.get("enchantments").isJsonArray() && entry.getAsJsonArray("enchantments").size() > 0) {
			List<String> ench = new ArrayList<>();
			entry.getAsJsonArray("enchantments").forEach(e -> ench.add(e.getAsString()));
			extras.add("чары: " + String.join(", ", ench));
		}
		String durability = str(entry, "durability", "");
		if (!durability.isEmpty()) {
			extras.add("прочность " + durability);
		}
		if (!extras.isEmpty()) {
			text += " (" + String.join("; ", extras) + ")";
		}
		if (entry.has("contents") && entry.get("contents").isJsonObject() && entry.getAsJsonObject("contents").size() > 0) {
			List<String> sections = new ArrayList<>();
			for (Map.Entry<String, JsonElement> section : entry.getAsJsonObject("contents").entrySet()) {
				List<String> inner = new ArrayList<>();
				for (JsonObject i : objects(section.getValue())) {
					inner.add(item(i, names));
				}
				sections.add(SECTION_NAMES.getOrDefault(section.getKey(), section.getKey()) + ": " + String.join(", ", inner));
			}
			text += " [" + String.join(" | ", sections) + "]";
		}
		return text;
	}

	/** id из ответа ME-сети (в наличии и автокрафт). */
	public static Set<String> meIds(JsonObject data) {
		Set<String> ids = new TreeSet<>();
		for (JsonObject e : objects(data.get("items"))) {
			ids.add(str(e, "id", ""));
		}
		if (data.has("craftable") && data.get("craftable").isJsonArray()) {
			data.getAsJsonArray("craftable").forEach(c -> ids.add(c.getAsString()));
		}
		ids.remove("");
		return ids;
	}

	/** Содержимое ME-сети: с запросом — подходящие позиции, без — крупнейшие запасы. */
	public static String formatMeStorage(JsonObject data, Map<String, String> names, String query) {
		List<JsonObject> items = objects(data.get("items"));
		Set<String> craftable = new LinkedHashSet<>();
		if (data.has("craftable") && data.get("craftable").isJsonArray()) {
			data.getAsJsonArray("craftable").forEach(c -> craftable.add(c.getAsString()));
		}
		boolean powered = !data.has("powered") || !data.get("powered").isJsonPrimitive() || data.get("powered").getAsBoolean();
		String power = powered ? "питание есть" : "⚠ НЕТ ПИТАНИЯ — содержимое может быть недоступно";
		int totalTypes = data.has("total_types") && data.get("total_types").isJsonPrimitive()
				? data.get("total_types").getAsInt() : items.size();
		List<String> lines = new ArrayList<>();
		lines.add("ME-сеть (" + str(data, "source", "?") + "): видов ресурсов " + totalTypes
				+ ", рецептов автокрафта " + craftable.size() + "; " + power + ".");
		String q = query == null ? "" : query.strip();
		if (!q.isEmpty()) {
			String[] words = q.toLowerCase(Locale.ROOT).split("\\s+");
			List<JsonObject> found = new ArrayList<>();
			for (JsonObject e : items) {
				if (matches(words, str(e, "id", "") + " " + str(e, "name", "") + " " + names.getOrDefault(str(e, "id", ""), ""))) {
					found.add(e);
				}
			}
			lines.add("По запросу «" + q + "» в наличии: " + found.size());
			for (JsonObject e : found.subList(0, Math.min(MAX_ME_LINES, found.size()))) {
				String id = str(e, "id", "");
				lines.add("- " + label(names, id, str(e, "name", id)) + ": " + amount(e)
						+ (craftable.contains(id) ? " (есть автокрафт)" : ""));
			}
			Set<String> inStock = new LinkedHashSet<>();
			items.forEach(e -> inStock.add(str(e, "id", "")));
			List<String> onlyCraft = new ArrayList<>();
			for (String c : new TreeSet<>(craftable)) {
				if (!inStock.contains(c) && matches(words, c + "  " + names.getOrDefault(c, ""))) {
					onlyCraft.add(label(names, c, c));
				}
			}
			if (!onlyCraft.isEmpty()) {
				lines.add("Нет в наличии, но можно заказать автокрафтом: "
						+ String.join(", ", onlyCraft.subList(0, Math.min(15, onlyCraft.size()))));
			}
		} else {
			lines.add("Крупнейшие запасы (первые " + Math.min(MAX_ME_LINES, items.size()) + "):");
			for (JsonObject e : items.subList(0, Math.min(MAX_ME_LINES, items.size()))) {
				String id = str(e, "id", "");
				lines.add("- " + label(names, id, str(e, "name", id)) + ": " + amount(e));
			}
		}
		return String.join("\n", lines);
	}

	private static String amount(JsonObject e) {
		if (!e.has("amount") || !e.get("amount").isJsonPrimitive()) {
			return "?";
		}
		JsonElement a = e.get("amount");
		if (a.getAsJsonPrimitive().isNumber()) {
			double d = a.getAsDouble();
			return d == Math.rint(d) ? Long.toString((long) d) : Double.toString(d);
		}
		return a.getAsString();
	}

	private static String label(Map<String, String> names, String id, String fallback) {
		String name = names.get(id);
		return name != null ? name : fallback + " [" + id + "]";
	}

	private static boolean matches(String[] words, String text) {
		String lower = text.toLowerCase(Locale.ROOT);
		for (String w : words) {
			if (!w.isEmpty() && !lower.contains(w)) {
				return false;
			}
		}
		return true;
	}

	/** id предметов во всех хранилищах рядом. */
	public static Set<String> nearbyIds(JsonObject data) {
		Set<String> ids = new TreeSet<>();
		for (JsonObject c : objects(data.get("containers"))) {
			for (JsonObject i : objects(c.get("items"))) {
				ids.add(str(i, "id", ""));
			}
		}
		ids.remove("");
		return ids;
	}

	public record Hit(JsonObject container, JsonObject item) {
	}

	/** (хранилище, предмет) для предметов, подходящих под запрос (все слова — в id или названиях). */
	public static List<Hit> matching(JsonObject data, Map<String, String> names, String query) {
		String[] words = query.toLowerCase(Locale.ROOT).split("\\s+");
		List<Hit> hits = new ArrayList<>();
		for (JsonObject c : objects(data.get("containers"))) {
			for (JsonObject i : objects(c.get("items"))) {
				String id = str(i, "id", "");
				if (matches(words, id + " " + names.getOrDefault(id, ""))) {
					hits.add(new Hit(c, i));
				}
			}
		}
		return hits;
	}

	/** Хранилища рядом с игроком. Без координат: нужное подсвечивается в игре. */
	public static String formatNearby(JsonObject data, Map<String, String> names, String query, int highlighted) {
		List<JsonObject> containers = objects(data.get("containers"));
		int totalFound = data.has("total_found") && data.get("total_found").isJsonPrimitive()
				? data.get("total_found").getAsInt() : containers.size();
		String head = "Хранилища в радиусе " + str(data, "radius", "?") + " блоков от игрока: " + totalFound + " с содержимым";
		int skipped = data.has("skipped_unlooted") && data.get("skipped_unlooted").isJsonPrimitive()
				? data.get("skipped_unlooted").getAsInt() : 0;
		if (skipped > 0) {
			head += "; ещё " + skipped + " с нетронутым лутом (не показываю)";
		}
		List<String> lines = new ArrayList<>();
		lines.add(head + ".");
		String q = query == null ? "" : query.strip();
		if (!q.isEmpty()) {
			List<Hit> hits = matching(data, names, q);
			long total = 0;
			Set<JsonObject> places = new LinkedHashSet<>();
			for (Hit h : hits) {
				total += count(h.item());
				places.add(h.container());
			}
			lines.add("«" + q + "»: найдено " + total + " шт. в " + places.size() + " хранилищах");
			for (Hit h : hits.subList(0, Math.min(MAX_CONTAINER_LINES, hits.size()))) {
				lines.add("- " + count(h.item()) + "× " + names.getOrDefault(str(h.item(), "id", ""), str(h.item(), "id", ""))
						+ " — " + containerName(h.container()));
			}
			if (highlighted > 0) {
				lines.add("Эти хранилища (" + highlighted + ") подсвечены в игре золотым контуром на 30 секунд — видно сквозь стены. "
						+ "Координаты игроку не называй, просто скажи, что подсветил.");
			}
		} else {
			for (JsonObject c : containers.subList(0, Math.min(MAX_CONTAINER_LINES, containers.size()))) {
				List<JsonObject> items = new ArrayList<>(objects(c.get("items")));
				items.sort((a, b) -> Integer.compare(count(b), count(a)));
				List<String> shown = new ArrayList<>();
				for (JsonObject i : items.subList(0, Math.min(8, items.size()))) {
					String id = str(i, "id", "");
					shown.add(count(i) + "× " + names.getOrDefault(id, id));
				}
				String more = items.size() > 8 ? " и ещё " + (items.size() - 8) + " видов" : "";
				lines.add("- " + containerName(c) + ": " + String.join(", ", shown) + more);
			}
		}
		return String.join("\n", lines);
	}

	private static String containerName(JsonObject c) {
		return c.has("name") && !c.get("name").isJsonNull() ? c.get("name").getAsString() : str(c, "block", "?");
	}

	private static int count(JsonObject item) {
		return item.has("count") && item.get("count").isJsonPrimitive() ? item.get("count").getAsInt() : 0;
	}

	static String str(JsonObject o, String key, String fallback) {
		return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : fallback;
	}
}
