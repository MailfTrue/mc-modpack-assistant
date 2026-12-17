package dev.modpack.bridge.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SnbtQuestsTest {
	@Test
	void snbtFtbFlavour() {
		Map<String, Object> data = Snbt.parseCompound("""
				{
				    id: "A1"
				    size: 1.5d
				    count: 3L
				    flag: true
				    list: [I; 1, 2, 3]
				    nested: { "quoted key": "a \\"b\\"", bare: minecraft:stone }
				    lines: [
				        "&7first"
				        ""
				    ]
				}""");
		assertEquals("A1", data.get("id"));
		assertEquals(1.5, data.get("size"));
		assertEquals(3L, data.get("count"));
		assertEquals(true, data.get("flag"));
		assertEquals(List.of(1L, 2L, 3L), data.get("list"));
		assertEquals(Map.of("quoted key", "a \"b\"", "bare", "minecraft:stone"), data.get("nested"));
		assertEquals(List.of("&7first", ""), data.get("lines"));
	}

	@Test
	void snbtErrors() {
		assertThrows(Snbt.SnbtException.class, () -> Snbt.parse("{a: \"unterminated}"));
		assertThrows(Snbt.SnbtException.class, () -> Snbt.parse("{a: 1} extra"));
	}

	@Test
	void cleanColorCodes() {
		assertEquals("How To: Questing! & more", Quests.clean("&f&lHow To&r: &aQuesting! \\& more"));
	}

	static Path server(Path tmp) throws Exception {
		Path quests = tmp.resolve("config/ftbquests/quests");
		Files.createDirectories(quests.resolve("chapters"));
		Files.writeString(quests.resolve("chapter_groups.snbt"),
				"{chapter_groups: [{id: \"G1\", title: \"&6Campaign\"}]}", StandardCharsets.UTF_8);
		Files.writeString(quests.resolve("chapters/main.snbt"), """
				{
				    id: "C1"
				    group: "G1"
				    title: "&eMain Story"
				    quests: [
				        {
				            id: "Q1"
				            title: "Start"
				            tasks: [{ id: "T1", type: "checkmark" }]
				        }
				        {
				            id: "Q2"
				            dependencies: ["Q1"]
				            description: ["&7Kill it.", "{@pagebreak}", "Mátalo."]
				            tasks: [{ id: "T2", type: "kill", entity: "mymod:boss", value: 1L }]
				            rewards: [{ id: "R1", type: "item", item: "minecraft:diamond" }]
				        }
				    ]
				}""", StandardCharsets.UTF_8);
		Path progress = tmp.resolve("world/ftbquests");
		Files.createDirectories(progress);
		Files.writeString(progress.resolve("team.snbt"), "{name: \"vasya#123\", completed: { Q1: 1700L }}",
				StandardCharsets.UTF_8);
		return tmp;
	}

	@Test
	void loadQuestsAndProgress(@TempDir Path tmp) throws Exception {
		Path server = server(tmp);
		Map<String, Quests.Quest> quests = byId(Quests.load(server));
		assertEquals("Main Story", quests.get("Q1").chapter);
		assertEquals("Campaign", quests.get("Q1").group);
		assertEquals("mymod:boss", quests.get("Q2").title); // без названия — по цели задачи, как в FTB
		assertEquals("Kill it.", quests.get("Q2").description); // только первая (английская) страница
		assertEquals(List.of("убить mymod:boss"), quests.get("Q2").tasks);
		assertEquals(List.of("minecraft:diamond"), quests.get("Q2").rewards);
		List<Quests.Team> teams = Quests.loadTeams(server);
		assertEquals("vasya#123", teams.get(0).name());
		assertEquals(List.of("Q2"), Quests.available(List.copyOf(quests.values()), teams.get(0).completed())
				.stream().map(q -> q.id).toList());
	}

	@Test
	void availableRespectsMinDependencies() {
		List<Quests.Quest> quests = List.of(
				quest("A", List.of(), 0), quest("B", List.of(), 0),
				quest("C", List.of("A", "B"), 0), quest("D", List.of("A", "B"), 1));
		assertEquals(List.of("B", "D"),
				Quests.available(quests, Map.of("A", 1L)).stream().map(q -> q.id).toList());
	}

	private static Quests.Quest quest(String id, List<String> deps, int need) {
		return new Quests.Quest(id, "c", "ch", "", id, deps, need);
	}

	@Test
	void englishOriginalsAttached(@TempDir Path tmp) throws Exception {
		Path server = server(tmp);
		Path original = server.resolve("modpack-bridge/quests-original/quests/chapters");
		Files.createDirectories(original);
		Files.writeString(original.resolve("main.snbt"),
				"{id: \"C1\", title: \"Main Story\", quests: [{id: \"Q1\", title: \"Start\", tasks: []}]}",
				StandardCharsets.UTF_8);
		Path chapter = server.resolve("config/ftbquests/quests/chapters/main.snbt");
		Files.writeString(chapter, Files.readString(chapter).replace("title: \"Start\"", "title: \"Начало\""),
				StandardCharsets.UTF_8);
		Map<String, Quests.Quest> quests = byId(Quests.load(server));
		assertEquals("Начало", quests.get("Q1").title);
		assertEquals("Start", quests.get("Q1").titleEn);
		assertEquals("Main Story", quests.get("Q1").chapterEn);
		assertEquals("", quests.get("Q2").titleEn);
		assertTrue(quests.get("Q1").tasks.size() == 1);
	}

	private static Map<String, Quests.Quest> byId(List<Quests.Quest> quests) {
		Map<String, Quests.Quest> out = new HashMap<>();
		for (Quests.Quest q : quests) {
			out.put(q.id, q);
		}
		return out;
	}
}
