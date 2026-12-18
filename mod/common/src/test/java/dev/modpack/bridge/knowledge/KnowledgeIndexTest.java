package dev.modpack.bridge.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KnowledgeIndexTest {
	private static final String ITEMS = """
			{
			  "minecraft:iron_ingot": {"key": "item.minecraft.iron_ingot", "name": "Iron Ingot"},
			  "minecraft:stick": {"key": "item.minecraft.stick", "name": "Stick"},
			  "minecraft:iron_pickaxe": {"key": "item.minecraft.iron_pickaxe", "name": "Iron Pickaxe"},
			  "minecraft:oak_log": {"key": "block.minecraft.oak_log", "name": "Oak Log"},
			  "minecraft:oak_planks": {"key": "block.minecraft.oak_planks", "name": "Oak Planks"},
			  "minecraft:raw_iron": {"key": "item.minecraft.raw_iron", "name": "Raw Iron"},
			  "mymod:mythril_ingot": {"key": "item.mymod.mythril_ingot", "name": "Mythril Ingot"}
			}""";
	private static final String TAGS = "{\"minecraft:oak_logs\": [\"minecraft:oak_log\"]}";
	private static final String RECIPES = """
			[
			  {"id": "minecraft:iron_pickaxe", "type": "minecraft:crafting", "result": "minecraft:iron_pickaxe", "count": 1,
			   "ingredients": [{"items": ["minecraft:iron_ingot"]}, {"items": ["minecraft:iron_ingot"]}, {"items": ["minecraft:iron_ingot"]},
			                   null, {"items": ["minecraft:stick"]}, null, null, {"items": ["minecraft:stick"]}, null],
			   "width": 3, "height": 3},
			  {"id": "minecraft:oak_planks", "type": "minecraft:crafting", "result": "minecraft:oak_planks", "count": 4,
			   "ingredients": [{"tag": "minecraft:oak_logs"}]},
			  {"id": "minecraft:iron_ingot_from_smelting_raw_iron", "type": "minecraft:smelting", "result": "minecraft:iron_ingot",
			   "count": 1, "ingredients": [{"items": ["minecraft:raw_iron"]}], "time": 200, "xp": 0.7},
			  {"id": "mymod:weird", "type": "mymod:infusion", "result": "mymod:mythril_ingot", "count": 1, "ingredients": []}
			]""";
	private static final String MODS = "[{\"id\": \"mymod\", \"name\": \"My Mod\", \"version\": \"1.2.3\"},"
			+ " {\"id\": \"minecraft\", \"name\": \"Minecraft\", \"version\": \"1.20.1\"}]";

	@TempDir
	Path server;
	KnowledgeIndex knowledge;

	static void writeExport(Path server, long stamp) throws Exception {
		Path export = server.resolve(KnowledgeIndex.EXPORT_DIR);
		Files.createDirectories(export);
		Files.writeString(export.resolve("items.json"), ITEMS, StandardCharsets.UTF_8);
		Files.writeString(export.resolve("tags.json"), TAGS, StandardCharsets.UTF_8);
		Files.writeString(export.resolve("recipes.json"), RECIPES, StandardCharsets.UTF_8);
		Files.writeString(export.resolve("mods.json"), MODS, StandardCharsets.UTF_8);
		Files.writeString(export.resolve("meta.json"), "{\"format\": 1, \"exported_at\": " + stamp + "}", StandardCharsets.UTF_8);
	}

	@BeforeEach
	void build() throws Exception {
		writeExport(server, 1000);
		knowledge = new KnowledgeIndex(server);
		// Без сети и jar-файлов: собираем снимок напрямую, как rebuild(), но с готовыми русскими названиями.
		KnowledgeIndex.Data data = KnowledgeIndex.build(server.resolve(KnowledgeIndex.EXPORT_DIR),
				Map.of("item.minecraft.iron_ingot", "Железный слиток"), List.of());
		setData(knowledge, data);
	}

	static void setData(KnowledgeIndex knowledge, KnowledgeIndex.Data data) throws Exception {
		var field = KnowledgeIndex.class.getDeclaredField("data");
		field.setAccessible(true);
		field.set(knowledge, data);
	}

	@Test
	void findItemByWordsPrefixAndId() {
		assertTrue(knowledge.findItem("iron ingot").contains("minecraft:iron_ingot"));
		assertTrue(knowledge.findItem("iron ingot").contains("Железный слиток"));
		assertTrue(knowledge.findItem("железный").contains("minecraft:iron_ingot"));
		assertTrue(knowledge.findItem("mythr").contains("mymod:mythril_ingot"));
		assertTrue(knowledge.findItem("minecraft:iron_pickaxe").contains("Iron Pickaxe"));
		assertTrue(knowledge.findItem("unobtainium").contains("не найдено"));
	}

	@Test
	void shapedRecipeAsGrid() {
		String text = knowledge.itemRecipes("minecraft:iron_pickaxe", "produce", 8);
		assertTrue(text.contains("сетка 3×3"), text);
		assertTrue(text.contains("A A A") && text.contains(". B ."), text);
		assertTrue(text.contains("A = Iron Ingot / Железный слиток [minecraft:iron_ingot]"), text);
	}

	@Test
	void tagIngredientAndCooking() {
		assertTrue(knowledge.itemRecipes("minecraft:oak_planks", "produce", 8)
				.contains("любой из #minecraft:oak_logs: Oak Log"));
		String smelting = knowledge.itemRecipes("minecraft:iron_ingot", "produce", 8);
		assertTrue(smelting.contains("время 10 с, опыт 0.7"), smelting);
	}

	@Test
	void usesIncludeTags() {
		assertTrue(knowledge.itemRecipes("minecraft:iron_ingot", "use", 8).contains("minecraft:iron_pickaxe"));
		assertTrue(knowledge.itemRecipes("minecraft:oak_log", "use", 8).contains("minecraft:oak_planks"));
	}

	@Test
	void specialAndMissing() {
		assertTrue(knowledge.itemRecipes("mymod:mythril_ingot", "produce", 8).contains("не раскрываются"));
		assertTrue(knowledge.itemRecipes("minecraft:raw_iron", "produce", 8).contains("рецептов крафта нет"));
		assertTrue(knowledge.itemRecipes("mymod:nothing", "produce", 8).contains("нет на сервере"));
	}

	@Test
	void modsAndTags() {
		assertTrue(knowledge.mods("my").contains("My Mod (mymod) 1.2.3"));
		assertFalse(knowledge.mods("my").contains("Minecraft (minecraft)"));
		assertEquals("#minecraft:oak_logs (1): Oak Log [minecraft:oak_log]", knowledge.tagItems("#minecraft:oak_logs"));
	}

	@Test
	void exportStampAndEnsure() throws Exception {
		assertEquals(1000L, KnowledgeIndex.exportStamp(server));
		KnowledgeIndex fresh = new KnowledgeIndex(server);
		assertFalse(fresh.available());
		assertTrue(fresh.ensure()); // пересборка без сети: ваниль не скачается, но индекс построится
		assertTrue(fresh.available());
		assertTrue(fresh.findItem("stick").contains("minecraft:stick"));
	}

	@Test
	void questsSearchAndProgress(@TempDir Path tmp) throws Exception {
		Path quests = SnbtQuestsTest.server(tmp);
		writeExport(quests, 5);
		KnowledgeIndex k = new KnowledgeIndex(quests);
		setData(k, KnowledgeIndex.build(quests.resolve(KnowledgeIndex.EXPORT_DIR), Map.of(), Quests.load(quests)));
		String found = k.searchQuests("boss", 6);
		assertTrue(found.contains("Квест «mymod:boss» — глава Main Story (Campaign)"), found);
		assertTrue(found.contains("Задачи: убить mymod:boss"), found);
		assertTrue(found.contains("Требует: Start"), found);
		assertTrue(k.searchQuests("nothing_here", 6).contains("не найдено"));
		String progress = k.teamProgress("vasya");
		assertTrue(progress.contains("Команда vasya#123: выполнено квестов 1 из 2"), progress);
		assertTrue(progress.contains("- mymod:boss [Main Story] (id Q2)"), progress);
	}

	@Test
	void textIndexPrefixAndRanking() {
		TextIndex index = new TextIndex(1.0, 5.0);
		index.add("a:x", "Iron Ingot");
		index.add("b:y", "Iron Block");
		index.add("c:z", "Gold Ingot");
		index.seal();
		assertEquals(List.of(0), index.search("iron ingot", 10));
		assertEquals(2, index.search("ing", 10).size());
		assertTrue(index.search("silver", 10).isEmpty());
		assertEquals(List.of("minecraft:iron_ingot", "zelezo"), TextIndex.tokenize("Minecraft:Iron_Ingot — Železo"));
	}
}
