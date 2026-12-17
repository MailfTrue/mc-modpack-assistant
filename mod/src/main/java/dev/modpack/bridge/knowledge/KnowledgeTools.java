package dev.modpack.bridge.knowledge;

import com.google.gson.JsonObject;
import dev.modpack.bridge.llm.LlmTool;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Инструменты знаний для модели: индекс сборки (pack) и живые данные сервера. */
public final class KnowledgeTools {
	private final KnowledgeIndex knowledge;
	private final LiveServer live;

	public KnowledgeTools(KnowledgeIndex knowledge, LiveServer live) {
		this.knowledge = knowledge;
		this.live = live;
	}

	public List<LlmTool> tools() {
		List<LlmTool> tools = new ArrayList<>();
		tools.add(LlmTool.of("find_item",
				"Найти предмет/блок сборки по названию (англ. или рус., можно часть) или id. "
						+ "Возвращает точные id и сколько есть рецептов. Начинай с него, если не знаешь точный id.",
				LlmTool.Schema.object()
						.string("query", "название или id, например 'mythril ingot' или 'minecraft:iron_ingot'")
						.required("query").build(),
				input -> knowledge.findItem(LlmTool.string(input, "query"))));
		tools.add(LlmTool.of("item_recipes",
				"Точные рецепты с сервера (итоговые: с датапаками и изменениями сборки). "
						+ "mode='produce' — как получить предмет; mode='use' — где он используется как ингредиент.",
				LlmTool.Schema.object()
						.string("item_id", "точный id, например 'minecraft:iron_pickaxe'")
						.enumeration("mode", "по умолчанию produce", "produce", "use")
						.integer("limit", "по умолчанию 8", 1, 20)
						.required("item_id").build(),
				input -> knowledge.itemRecipes(LlmTool.string(input, "item_id"),
						"use".equals(LlmTool.string(input, "mode")) ? "use" : "produce",
						LlmTool.integer(input, "limit", KnowledgeIndex.MAX_RECIPES))));
		tools.add(LlmTool.of("tag_items", "Какие предметы входят в тег, например 'c:ingots/iron'.",
				LlmTool.Schema.object().string("tag", "тег без #").required("tag").build(),
				input -> knowledge.tagItems(LlmTool.string(input, "tag"))));
		tools.add(LlmTool.of("list_mods",
				"Установленные на сервере моды с версиями. query — фильтр по названию/id (пусто — все).",
				LlmTool.Schema.object().string("query", "часть названия или id").build(),
				input -> knowledge.mods(LlmTool.string(input, "query"))));
		tools.add(LlmTool.of("search_quests",
				"Поиск по квестам сборки (книга квестов FTB Quests или Waybound — главный гайд по прогрессии): название, глава, задачи, "
						+ "награды, требования и описание. Ищи по-русски или по-английски (босс, предмет, глава).",
				LlmTool.Schema.object()
						.string("query", "например 'wither', 'nether', 'diamond' или название главы")
						.required("query").build(),
				input -> knowledge.searchQuests(LlmTool.string(input, "query"), KnowledgeIndex.MAX_QUESTS)));
		tools.add(LlmTool.of("team_progress",
				"Прогресс по квестам на сервере: сколько выполнено по главам, последние выполненные и какие квесты "
						+ "доступны сейчас. Для вопросов «что нам делать дальше», «на каком мы этапе».",
				LlmTool.Schema.object().string("player", "ник игрока (пусто — все команды)").build(),
				input -> knowledge.teamProgress(LlmTool.string(input, "player"))));
		tools.add(LlmTool.of("player_inventory",
				"Текущий инвентарь игрока онлайн (прямо с сервера): броня, аксессуары (кольца, амулеты и др.), руки, "
						+ "хотбар, инвентарь, эндер-сундук, рюкзак на спине и содержимое рюкзаков/шалкеров, "
						+ "чары и прочность. Для вопросов «что у меня есть», «что улучшить», «хватит ли ресурсов на крафт».",
				LlmTool.Schema.object().string("player", "ник игрока в Minecraft").required("player").build(),
				input -> inventory(LlmTool.string(input, "player"))));
		tools.add(LlmTool.of("me_storage",
				"Содержимое ME-сети Applied Energistics 2 (только чтение): сколько чего лежит и что умеет автокрафт. "
						+ "Сеть находится по привязанному беспроводному терминалу в инвентаре игрока или по ME-блоку, на который "
						+ "он смотрел, задавая вопрос /ai. query — фильтр по названию (рус./англ.) или id; пусто — крупнейшие запасы.",
				LlmTool.Schema.object()
						.string("player", "ник игрока в Minecraft")
						.string("query", "что искать, например 'железо' или 'ae2:certus_quartz'")
						.required("player").build(),
				input -> meStorage(LlmTool.string(input, "player"), LlmTool.string(input, "query"))));
		tools.add(LlmTool.of("nearby_containers",
				"Сундуки, бочки, шалкеры и модовые хранилища в радиусе 16 блоков от игрока (только чтение): что где лежит, "
						+ "а найденные по query хранилища подсвечиваются в игре на 30 секунд. Нетронутый лут и ME-блоки не показываются. "
						+ "query — что искать (рус./англ. название или id); пусто — содержимое всех хранилищ рядом.",
				LlmTool.Schema.object()
						.string("player", "ник игрока в Minecraft")
						.string("query", "что искать, например 'алмаз' или 'minecraft:coal'")
						.required("player").build(),
				input -> nearby(LlmTool.string(input, "player"), LlmTool.string(input, "query"))));
		return tools;
	}

	public String inventory(String rawPlayer) {
		String player = rawPlayer.strip();
		if (player.isEmpty()) {
			return "Укажи ник игрока.";
		}
		if (live == null || !live.connected()) {
			return "Сервер сейчас не подключён — инвентарь посмотреть нельзя.";
		}
		JsonObject data;
		try {
			data = live.inventory(player);
		} catch (LiveServer.LiveException e) {
			List<String> online = live.online();
			return "Не удалось: " + e.getMessage() + "." + (online.isEmpty() ? "" : " Сейчас в сети: " + String.join(", ", online) + ".");
		}
		return LiveFormat.formatInventory(data, knowledge.names(LiveFormat.inventoryIds(data)));
	}

	public String meStorage(String rawPlayer, String query) {
		String player = rawPlayer.strip();
		if (player.isEmpty()) {
			return "Укажи ник игрока: ME-сеть ищется по его беспроводному терминалу или ME-блоку, на который он смотрел.";
		}
		if (live == null || !live.connected()) {
			return "Сервер сейчас не подключён — ME-сеть посмотреть нельзя.";
		}
		JsonObject data;
		try {
			data = live.meStorage(player);
		} catch (LiveServer.LiveException e) {
			return "Не удалось: " + e.getMessage();
		}
		if (data.has("error")) {
			return data.get("error").getAsString();
		}
		return LiveFormat.formatMeStorage(data, knowledge.names(LiveFormat.meIds(data)), query);
	}

	public String nearby(String rawPlayer, String query) {
		String player = rawPlayer.strip();
		if (player.isEmpty()) {
			return "Укажи ник игрока: хранилища ищутся вокруг него.";
		}
		if (live == null || !live.connected()) {
			return "Сервер сейчас не подключён — хранилища посмотреть нельзя.";
		}
		JsonObject data;
		try {
			data = live.nearbyContainers(player);
		} catch (LiveServer.LiveException e) {
			return "Не удалось: " + e.getMessage();
		}
		Map<String, String> names = knowledge.names(LiveFormat.nearbyIds(data));
		int highlighted = 0;
		if (query != null && !query.isBlank()) {
			Set<String> positions = new LinkedHashSet<>();
			for (LiveFormat.Hit hit : LiveFormat.matching(data, names, query)) {
				if (hit.container().has("pos")) {
					positions.add(hit.container().get("pos").getAsString());
				}
			}
			if (!positions.isEmpty()) {
				try {
					highlighted = live.highlight(player, new ArrayList<>(positions));
				} catch (LiveServer.LiveException e) {
					// без подсветки — просто ответим списком
				}
			}
		}
		return LiveFormat.formatNearby(data, names, query, highlighted);
	}
}
