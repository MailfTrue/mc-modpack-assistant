package dev.modpack.bridge.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LiveFormatTest {
	private static final JsonObject INVENTORY = JsonParser.parseString("""
			{
			  "player": "Steve",
			  "selected_hotbar_slot": 1,
			  "armor": {"head": {"id": "minecraft:iron_helmet", "count": 1, "durability": "120/165"}},
			  "hotbar": [
			    {"id": "minecraft:diamond_sword", "count": 1, "slot": 1, "enchantments": ["minecraft:sharpness 3"]},
			    {"id": "minecraft:torch", "count": 32, "slot": 2}
			  ],
			  "main": [{"id": "minecraft:cobblestone", "count": 128}],
			  "ender_chest": [
			    {"id": "minecraft:shulker_box", "count": 1, "contents": {"items": [{"id": "minecraft:diamond", "count": 5}]}}
			  ],
			  "worn_backpack": {
			    "id": "travelersbackpack:standard", "count": 1,
			    "contents": {
			      "Inventory": [{"id": "minecraft:coal", "count": 40}],
			      "ToolsInventory": [{"id": "minecraft:iron_pickaxe", "count": 1}]
			    }
			  },
			  "accessories": [
			    {"slot": "ring", "items": [{"id": "artifacts:onion_ring", "count": 1}]},
			    {"slot": "back", "items": [], "cosmetic": [{"id": "mymod:cape", "count": 1}]}
			  ]
			}""").getAsJsonObject();

	@Test
	void formatInventory() {
		String text = LiveFormat.formatInventory(INVENTORY,
				Map.of("minecraft:diamond_sword", "Diamond Sword / Алмазный меч [minecraft:diamond_sword]"));
		assertTrue(text.contains("Броня: голова — minecraft:iron_helmet [minecraft:iron_helmet] (прочность 120/165)"), text);
		assertTrue(text.contains("В руке: Diamond Sword / Алмазный меч [minecraft:diamond_sword] (чары: minecraft:sharpness 3)"), text);
		assertTrue(text.contains("32× minecraft:torch"), text);
		assertTrue(text.contains("Инвентарь: 128× minecraft:cobblestone"), text);
		assertTrue(text.contains("Эндер-сундук: minecraft:shulker_box [minecraft:shulker_box] [внутри: 5× minecraft:diamond"), text);
		assertTrue(text.contains("Рюкзак на спине: travelersbackpack:standard"), text);
		assertTrue(text.contains("[хранилище: 40× minecraft:coal [minecraft:coal] | инструменты: minecraft:iron_pickaxe"), text);
		assertTrue(text.contains("Аксессуары: ring — artifacts:onion_ring [artifacts:onion_ring]; "), text);
		assertTrue(text.contains("back — пусто (внешний вид: mymod:cape [mymod:cape])"), text);
		assertTrue(LiveFormat.inventoryIds(INVENTORY).contains("minecraft:coal"));
	}

	private static final JsonObject ME = JsonParser.parseString("""
			{
			  "source": "беспроводной терминал", "powered": true, "total_types": 3,
			  "items": [
			    {"id": "minecraft:iron_ingot", "name": "Iron Ingot", "amount": 1200},
			    {"id": "minecraft:cobblestone", "name": "Cobblestone", "amount": 900},
			    {"id": "minecraft:water", "type": "ae2:f", "amount": 81000}
			  ],
			  "craftable": ["minecraft:iron_ingot", "ae2:logic_processor"]
			}""").getAsJsonObject();

	@Test
	void meStorageQueryUsesRussianNames() {
		Map<String, String> names = Map.of("minecraft:iron_ingot", "Iron Ingot / Железный слиток [minecraft:iron_ingot]");
		String text = LiveFormat.formatMeStorage(ME, names, "железный");
		assertTrue(text.contains("видов ресурсов 3, рецептов автокрафта 2"), text);
		assertTrue(text.contains("- Iron Ingot / Железный слиток [minecraft:iron_ingot]: 1200 (есть автокрафт)"), text);
		assertFalse(text.contains("Cobblestone"));
	}

	@Test
	void meStorageTopAndCraftOnly() {
		assertTrue(LiveFormat.formatMeStorage(ME, Map.of(), "").contains("Крупнейшие запасы"));
		String text = LiveFormat.formatMeStorage(ME, Map.of(), "processor");
		assertTrue(text.contains("можно заказать автокрафтом: ae2:logic_processor"), text);
	}

	private static final JsonObject NEARBY = JsonParser.parseString("""
			{
			  "radius": 16, "player_pos": "0 64 0", "skipped_unlooted": 1, "total_found": 2,
			  "containers": [
			    {"block": "minecraft:chest", "name": "Chest", "pos": "2 64 0", "distance": 2,
			     "items": [{"id": "minecraft:diamond", "count": 12}, {"id": "minecraft:coal", "count": 64}]},
			    {"block": "minecraft:barrel", "name": "Barrel", "pos": "0 64 9", "distance": 9,
			     "items": [{"id": "minecraft:diamond", "count": 3}]}
			  ]
			}""").getAsJsonObject();

	@Test
	void nearbyQueryListsLocations() {
		Map<String, String> names = Map.of("minecraft:diamond", "Diamond / Алмаз [minecraft:diamond]");
		String text = LiveFormat.formatNearby(NEARBY, names, "алмаз", 0);
		assertTrue(text.contains("ещё 1 с нетронутым лутом (не показываю)"), text);
		assertTrue(text.contains("«алмаз»: найдено 15 шт. в 2 хранилищах"), text);
		assertTrue(text.contains("- 12× Diamond / Алмаз [minecraft:diamond] — Chest"), text);
		assertFalse(text.contains("2 64 0")); // координаты не показываем
		assertFalse(text.contains("coal"));
		assertTrue(LiveFormat.formatNearby(NEARBY, names, "алмаз", 2).contains("подсвечены"));
		assertEquals(2, LiveFormat.matching(NEARBY, names, "алмаз").size());
	}

	@Test
	void nearbyOverview() {
		String text = LiveFormat.formatNearby(NEARBY, Map.of(), "", 0);
		assertTrue(text.contains("- Chest: 64× minecraft:coal, 12× minecraft:diamond"), text);
	}

	@Test
	void toolsReportOfflinePlayer() {
		LiveServer live = new LiveServer() {
			@Override
			public boolean connected() {
				return true;
			}

			@Override
			public List<String> online() {
				return List.of("Steve");
			}

			@Override
			public int maxPlayers() {
				return 10;
			}

			@Override
			public JsonObject inventory(String player) throws LiveException {
				if (player.equals("Steve")) {
					return INVENTORY;
				}
				throw new LiveException("игрок не в сети");
			}

			@Override
			public JsonObject meStorage(String player) {
				return ME;
			}

			@Override
			public JsonObject nearbyContainers(String player) {
				return NEARBY;
			}

			@Override
			public int highlight(String player, List<String> positions) {
				return positions.size();
			}
		};
		KnowledgeTools tools = new KnowledgeTools(new KnowledgeIndex(java.nio.file.Path.of(".")), live);
		assertTrue(tools.inventory("Steve").contains("Инвентарь Steve"));
		String offline = tools.inventory("Alex");
		assertTrue(offline.contains("не в сети") && offline.contains("Сейчас в сети: Steve"), offline);
		assertTrue(tools.nearby("Steve", "diamond").contains("Эти хранилища (2) подсвечены"));
		assertTrue(new KnowledgeTools(new KnowledgeIndex(java.nio.file.Path.of(".")), null).inventory("Steve")
				.contains("не подключён"));
	}
}
