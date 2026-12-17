package dev.modpack.bridge.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WayboundTest {
	static final String PACK = """
			{
			  "schema": 1, "id": "waybound:quests", "revision": 4, "title": "Квесты", "chapters": [],
			  "types": [
			    {"id": "ftb:c1", "title": "§dОбучение", "appearance": {"icon": {"kind": "item", "resource": "minecraft:book"}}},
			    {"id": "ftb:c2", "title": "§cНезер", "chapter_group": {"id": "ftb:g1", "title": "§5Измерения"}}
			  ],
			  "quests": [
			    {"id": "ftb:q1", "type": "ftb:c1", "title": "§eДобро пожаловать!", "subtitle": "Нажми меня",
			     "description": "Первая §aстрока§r.\\n\\n\\n\\nВторая строка.",
			     "objectives": [{"id": "ftb:o1", "type": "waybound:checkmark", "version": 1, "data": {"count": 1}, "label": "Нажми на меня!"}],
			     "rewards": [{"id": "ftb:r1", "type": "waybound:item", "version": 1, "data": {"item": "minecraft:bread", "count": 3}}]},
			    {"id": "ftb:q2", "type": "ftb:c1", "title": "§2Инвентарь",
			     "prerequisites": {"mode": "any", "quests": ["ftb:q1"]},
			     "objectives": [{"id": "ftb:o2", "type": "waybound:have", "version": 1, "data": {"count": 4, "inventory_rule": "ftb_main", "item": "minecraft:oak_log"}},
			                    {"id": "ftb:o3", "type": "waybound:item_tag", "version": 1, "data": {"count": 1, "tag": "minecraft:logs"}}],
			     "rewards": [{"id": "ftb:r2", "type": "waybound:levels", "version": 1, "data": {"levels": 5}}]},
			    {"id": "ftb:q3", "type": "ftb:c2", "title": "",
			     "prerequisites": {"mode": "all", "quests": ["ftb:q1", "ftb:q2"]},
			     "objectives": [{"id": "ftb:o4", "type": "waybound:kill", "version": 1, "data": {"count": 2, "entity": "cataclysm:the_harbinger"}},
			                    {"id": "ftb:o5", "type": "waybound:dimension", "version": 1, "data": {"count": 1, "dimension": "minecraft:the_nether"}}],
			     "rewards": [{"id": "ftb:r3", "type": "waybound:loot_table", "version": 1, "data": {"mode": "random", "title": "Незеритовые слитки",
			                  "entries": [{"weight": 1, "reward": {"type": "waybound:item", "data": {"item": "minecraft:netherite_ingot", "count": 2}}}]}},
			                 {"id": "ftb:r4", "type": "waybound:command", "version": 1, "data": {"command": "/say hi"}}]},
			    {"id": "ftb:q4", "type": "ftb:c2", "title": "Двое из трёх",
			     "prerequisites": {"mode": "any", "quests": ["ftb:q1", "ftb:q2", "ftb:q3"]},
			     "objectives": [], "rewards": []}
			  ]
			}""";

	static Path server(Path tmp) throws IOException {
		Path quests = tmp.resolve("config/waybound/quests");
		Files.createDirectories(quests);
		Files.writeString(quests.resolve("pack.json"), PACK, StandardCharsets.UTF_8);
		// Мёртвый остаток FTB Quests, как у Better MC v65: не должен мешать.
		Files.createDirectories(tmp.resolve("config/ftbquests/quests/chapters"));
		Files.writeString(tmp.resolve("config/ftbquests/quests/chapters/old.snbt"),
				"{id: \"C9\", title: \"Old\", quests: [{id: \"Z1\", title: \"Stale\", tasks: []}]}", StandardCharsets.UTF_8);
		return tmp;
	}

	@Test
	void parsesBookChaptersTasksAndPrerequisites(@TempDir Path tmp) throws Exception {
		Map<String, Quests.Quest> q = byId(Quests.load(server(tmp)));
		assertEquals(4, q.size()); // FTB-остаток проигнорирован
		assertEquals("Добро пожаловать!", q.get("ftb:q1").title);
		assertEquals("Обучение", q.get("ftb:q1").chapter);
		assertEquals("", q.get("ftb:q1").group);
		assertEquals("Нажми меня", q.get("ftb:q1").subtitle);
		assertEquals("Первая строка.\n\nВторая строка.", q.get("ftb:q1").description);
		assertEquals(List.of("Нажми на меня! (отметить галочкой (прочитать))"), q.get("ftb:q1").tasks);
		assertEquals(List.of("3× minecraft:bread"), q.get("ftb:q1").rewards);

		assertEquals(List.of("принести/получить minecraft:oak_log ×4", "принести/получить #minecraft:logs"), q.get("ftb:q2").tasks);
		assertEquals(List.of("5 уровней опыта"), q.get("ftb:q2").rewards);
		assertEquals("1 уровень опыта", Quests.levels(1));
		assertEquals("22 уровня опыта", Quests.levels(22L));
		assertEquals("11 уровней опыта", Quests.levels(11));
		assertEquals(List.of("ftb:q1"), q.get("ftb:q2").dependencies);
		assertEquals(0, q.get("ftb:q2").minDependencies); // «any» из одного — всё равно обязательный

		assertEquals("cataclysm:the_harbinger", q.get("ftb:q3").title); // без названия — по цели задачи
		assertEquals("Незер", q.get("ftb:q3").chapter);
		assertEquals("Измерения", q.get("ftb:q3").group);
		assertEquals(List.of("убить cataclysm:the_harbinger ×2", "попасть в измерение minecraft:the_nether"), q.get("ftb:q3").tasks);
		assertEquals(List.of("случайная награда «Незеритовые слитки»: 2× minecraft:netherite_ingot"), q.get("ftb:q3").rewards);
		assertEquals(List.of("ftb:q1", "ftb:q2"), q.get("ftb:q3").dependencies);
		assertEquals(0, q.get("ftb:q3").minDependencies);
		assertEquals(1, q.get("ftb:q4").minDependencies);
	}

	@Test
	void availableFollowsAnyAndAll(@TempDir Path tmp) throws Exception {
		List<Quests.Quest> quests = Quests.load(server(tmp));
		List<String> open = Quests.available(quests, Map.of("ftb:q1", 1L)).stream().map(q -> q.id).toList();
		assertEquals(List.of("ftb:q2", "ftb:q4"), open);
	}

	@Test
	void englishOriginalFromBackup(@TempDir Path tmp) throws Exception {
		Path server = server(tmp);
		Files.createDirectories(server.resolve("config/waybound_backup_en_us"));
		Files.writeString(server.resolve("config/waybound_backup_en_us/pack.json"),
				PACK.replace("§eДобро пожаловать!", "§eWelcome!").replace("§dОбучение", "§dTutorial"), StandardCharsets.UTF_8);
		Map<String, Quests.Quest> q = byId(Quests.load(server));
		assertEquals("Welcome!", q.get("ftb:q1").titleEn);
		assertEquals("Tutorial", q.get("ftb:q1").chapterEn);
		assertTrue(Waybound.hasOriginal(server));
	}

	@Test
	void worldBookAndProgressFromNbt(@TempDir Path tmp) throws Exception {
		Path server = server(tmp);
		Files.writeString(server.resolve("server.properties"), "level-name=myworld\n", StandardCharsets.UTF_8);
		Files.writeString(server.resolve("usercache.json"),
				"[{\"name\": \"Steve\", \"uuid\": \"a84b1047-9f74-4452-b582-262c7976bc5e\", \"expiresOn\": \"x\"}]", StandardCharsets.UTF_8);
		String progress = "{\"solo:a84b1047-9f74-4452-b582-262c7976bc5e\":\"owner_0\",\"party:p1\":\"party_1\"}";
		String owner = "{\"solo:a84b1047-9f74-4452-b582-262c7976bc5e\":{"
				+ "\"ftb:q1\":{\"unlocked\":true,\"complete\":true,\"completed_at\":1797517542066},"
				+ "\"ftb:q2\":{\"unlocked\":true,\"complete\":false}}}";
		String party = "{\"party:p1\":{\"ftb:q1\":{\"complete\":true,\"completed_at\":5}}}";
		String parties = "{\"p1\":{\"name\":\"§bДрузья\",\"members\":[\"a84b1047-9f74-4452-b582-262c7976bc5e\"]}}";
		String definition = PACK.replace("§eДобро пожаловать!", "§eПривет из мира");
		Path data = server.resolve("myworld/data");
		Files.createDirectories(data);
		Files.write(data.resolve("waybound.dat"), nbt(Map.of(
				"progress", progress.getBytes(StandardCharsets.UTF_8),
				"parties", parties.getBytes(StandardCharsets.UTF_8),
				"owner_0", gzip(owner.getBytes(StandardCharsets.UTF_8)),
				"party_1", gzip(party.getBytes(StandardCharsets.UTF_8)),
				"definition", definition.getBytes(StandardCharsets.UTF_8))));

		Map<String, Quests.Quest> q = byId(Quests.load(server));
		assertEquals("Привет из мира", q.get("ftb:q1").title); // живая книга мира важнее config

		List<Quests.Team> teams = Quests.loadTeams(server);
		assertEquals(2, teams.size());
		assertEquals("Steve", teams.get(0).name());
		assertEquals(Map.of("ftb:q1", 1797517542066L), teams.get(0).completed());
		assertEquals("Друзья", teams.get(1).name());
	}

	/** Файл NBT как у Minecraft: gzip, корневой compound с compound "data" из байтовых массивов. */
	static byte[] nbt(Map<String, byte[]> data) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(bytes))) {
			out.writeByte(10);
			out.writeUTF("");
			out.writeByte(3);
			out.writeUTF("DataVersion");
			out.writeInt(3465);
			out.writeByte(10);
			out.writeUTF("data");
			out.writeByte(3);
			out.writeUTF("schema");
			out.writeInt(6);
			for (Map.Entry<String, byte[]> e : data.entrySet()) {
				out.writeByte(7);
				out.writeUTF(e.getKey());
				out.writeInt(e.getValue().length);
				out.write(e.getValue());
			}
			out.writeByte(0);
			out.writeByte(0);
		}
		return bytes.toByteArray();
	}

	static byte[] gzip(byte[] raw) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (GZIPOutputStream out = new GZIPOutputStream(bytes)) {
			out.write(raw);
		}
		return bytes.toByteArray();
	}

	private static Map<String, Quests.Quest> byId(List<Quests.Quest> quests) {
		Map<String, Quests.Quest> out = new HashMap<>();
		for (Quests.Quest q : quests) {
			out.put(q.id, q);
		}
		return out;
	}
}
