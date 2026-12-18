package dev.modpack.bridge.llm;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * Что помощник знает о сборке: название и заметки — из конфига, версия игры, загрузчик и число модов —
 * из выгрузки мода, перевод квестов — по наличию папки с оригиналами.
 */
public record PackInfo(String name, String notes, String minecraft, String loader, int modCount, boolean questsTranslated) {
	public static final String EXPORT_DIR = "modpack-bridge/export";
	public static final String QUESTS_ORIGINAL_DIR = "modpack-bridge/quests-original/quests";
	private static final Set<String> BUILTIN = Set.of("minecraft", "java", "fabricloader", "quilt_loader", "fabric-api", "forge", "neoforge");

	public PackInfo {
		name = name == null ? "" : name.strip();
		notes = notes == null ? "" : notes.strip();
		minecraft = minecraft == null ? "" : minecraft;
		loader = loader == null ? "" : loader;
	}

	public static PackInfo empty() {
		return new PackInfo("", "", "", "", 0, false);
	}

	public static PackInfo detect(Path serverDir, String name, String notes) {
		String minecraft = "";
		String loader = "";
		int modCount = 0;
		try {
			String text = Files.readString(serverDir.resolve(EXPORT_DIR).resolve("mods.json"), StandardCharsets.UTF_8);
			JsonArray mods = JsonParser.parseString(text).getAsJsonArray();
			Map<String, String> ids = new HashMap<>();
			for (JsonElement element : mods) {
				JsonObject mod = element.getAsJsonObject();
				String id = mod.has("id") ? mod.get("id").getAsString() : "";
				ids.put(id, mod.has("version") ? mod.get("version").getAsString() : "");
			}
			minecraft = ids.getOrDefault("minecraft", "");
			// Forge — первым: с Sinytra Connector в списке модов Forge есть и fabricloader.
			loader = ids.containsKey("neoforge") ? "NeoForge" : ids.containsKey("forge") ? "Forge"
					: ids.containsKey("fabricloader") ? "Fabric" : ids.containsKey("quilt_loader") ? "Quilt" : "";
			for (String id : ids.keySet()) {
				if (!BUILTIN.contains(id) && !id.startsWith("fabric-")) {
					modCount++;
				}
			}
		} catch (Exception e) {
			// выгрузки ещё нет — промпт будет без версии
		}
		boolean translated = Files.isDirectory(serverDir.resolve(QUESTS_ORIGINAL_DIR))
				|| dev.modpack.bridge.knowledge.Waybound.hasOriginal(serverDir);
		return new PackInfo(name, notes, minecraft, loader, modCount, translated);
	}

	public String describe() {
		StringBuilder details = new StringBuilder();
		String version = (loader + " " + minecraft).strip();
		if (!version.isEmpty()) {
			details.append(version);
		}
		if (modCount > 0) {
			if (details.length() > 0) {
				details.append(", ");
			}
			details.append("около ").append(modCount).append(" модов");
		}
		String title = name.isEmpty() ? "с модами" : "со сборкой " + name;
		String text = details.length() > 0 ? title + " (" + details + ")" : title;
		return notes.isEmpty() ? text : text + ". О сборке: " + notes;
	}

	public String versionHint() {
		return minecraft.isEmpty() ? "версию игры на сервере" : ("версию " + minecraft + " " + loader).strip();
	}
}
