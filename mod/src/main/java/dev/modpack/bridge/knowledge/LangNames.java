package dev.modpack.bridge.knowledge;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * Русские названия предметов: ключ перевода → текст.
 * На сервере есть только английский, поэтому русский собираем сами, по приоритету (последний побеждает):
 * ваниль (с серверов Mojang, кэшируется) < файлы ru_ru.json модов (включая вложенные jar) < ресурспаки сборки.
 */
public final class LangNames {
	private static final Logger LOG = LoggerFactory.getLogger("modpack-bridge/lang");
	public static final String LANG = "ru_ru";
	private static final Pattern LANG_FILE = Pattern.compile("^assets/[^/]+/lang/" + LANG + "\\.json$");
	private static final Pattern NESTED_JAR = Pattern.compile("^META-INF/jars/[^/]+\\.jar$");
	public static final String CACHE_DIR = "modpack-bridge/lang";
	private static final List<String> RESOURCE_PACK_DIRS = List.of("config/paxi/resourcepacks", "resourcepacks");
	private static final String VERSION_MANIFEST = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";
	private static final String ASSETS_URL = "https://resources.download.minecraft.net/%s/%s";
	private static final long MAX_NESTED_BYTES = 64L * 1024 * 1024;

	private LangNames() {
	}

	public static Map<String, String> load(Path serverDir, String minecraftVersion) {
		Map<String, String> names = new HashMap<>();
		if (minecraftVersion != null && !minecraftVersion.isBlank()) {
			names.putAll(vanilla(serverDir, minecraftVersion));
		}
		for (Path jar : files(serverDir.resolve("mods"), "*.jar")) {
			try (ZipFile archive = new ZipFile(jar.toFile())) {
				scan(archive, names, true, 0);
			} catch (IOException | RuntimeException e) {
				LOG.warn("язык: не прочитать {}", jar.getFileName());
			}
		}
		for (String dir : RESOURCE_PACK_DIRS) {
			for (Path pack : files(serverDir.resolve(dir), "*.zip")) {
				try (ZipFile archive = new ZipFile(pack.toFile())) {
					scan(archive, names, false, 0);
				} catch (IOException | RuntimeException e) {
					LOG.warn("язык: не прочитать {}", pack.getFileName());
				}
			}
		}
		return names;
	}

	private static List<Path> files(Path dir, String glob) {
		List<Path> out = new ArrayList<>();
		if (!Files.isDirectory(dir)) {
			return out;
		}
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, glob)) {
			for (Path p : stream) {
				out.add(p);
			}
		} catch (IOException e) {
			LOG.warn("язык: не прочитать папку {}", dir);
		}
		Collections.sort(out);
		return out;
	}

	private static void scan(ZipFile archive, Map<String, String> out, boolean nested, int depth) throws IOException {
		Enumeration<? extends ZipEntry> entries = archive.entries();
		while (entries.hasMoreElements()) {
			ZipEntry entry = entries.nextElement();
			String name = entry.getName();
			if (LANG_FILE.matcher(name).matches()) {
				try (InputStream in = archive.getInputStream(entry)) {
					out.putAll(strings(in.readAllBytes()));
				}
			} else if (nested && depth < 2 && NESTED_JAR.matcher(name).matches() && entry.getSize() < MAX_NESTED_BYTES) {
				try (InputStream in = archive.getInputStream(entry)) {
					scanNested(in.readAllBytes(), out, depth + 1);
				}
			}
		}
	}

	private static void scanNested(byte[] jar, Map<String, String> out, int depth) {
		try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(jar))) {
			ZipEntry entry;
			while ((entry = zip.getNextEntry()) != null) {
				String name = entry.getName();
				if (LANG_FILE.matcher(name).matches()) {
					out.putAll(strings(zip.readAllBytes()));
				} else if (depth < 2 && NESTED_JAR.matcher(name).matches()) {
					scanNested(zip.readAllBytes(), out, depth + 1);
				}
			}
		} catch (IOException | RuntimeException e) {
			// битый вложенный jar — пропускаем
		}
	}

	static Map<String, String> strings(byte[] raw) {
		Map<String, String> out = new HashMap<>();
		try {
			String text = new String(raw, StandardCharsets.UTF_8);
			if (text.startsWith("﻿")) {
				text = text.substring(1);
			}
			JsonElement root = JsonParser.parseString(text);
			if (!root.isJsonObject()) {
				return out;
			}
			for (Map.Entry<String, JsonElement> entry : root.getAsJsonObject().entrySet()) {
				JsonElement v = entry.getValue();
				if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isString()) {
					out.put(entry.getKey(), v.getAsString());
				}
			}
		} catch (RuntimeException e) {
			return Map.of();
		}
		return out;
	}

	private static Map<String, String> vanilla(Path serverDir, String version) {
		Path cache = serverDir.resolve(CACHE_DIR).resolve("minecraft-" + version + "-" + LANG + ".json");
		if (Files.exists(cache)) {
			try {
				return strings(Files.readAllBytes(cache));
			} catch (IOException e) {
				LOG.warn("язык: не прочитать кэш {}", cache);
			}
		}
		byte[] raw;
		try {
			raw = downloadVanilla(version);
		} catch (Exception e) {
			LOG.warn("язык: не удалось скачать ванильный {}: {}", LANG, e.toString());
			return Map.of();
		}
		try {
			Files.createDirectories(cache.getParent());
			Files.write(cache, raw);
		} catch (IOException e) {
			LOG.warn("язык: не записать кэш {}", cache);
		}
		return strings(raw);
	}

	private static byte[] downloadVanilla(String version) throws IOException, InterruptedException {
		HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
		JsonObject manifest = getJson(http, VERSION_MANIFEST);
		String versionUrl = null;
		for (JsonElement v : manifest.getAsJsonArray("versions")) {
			if (version.equals(v.getAsJsonObject().get("id").getAsString())) {
				versionUrl = v.getAsJsonObject().get("url").getAsString();
				break;
			}
		}
		if (versionUrl == null) {
			throw new IOException("версии " + version + " нет в манифесте");
		}
		String assetIndexUrl = getJson(http, versionUrl).getAsJsonObject("assetIndex").get("url").getAsString();
		JsonObject objects = getJson(http, assetIndexUrl).getAsJsonObject("objects");
		String hash = objects.getAsJsonObject("minecraft/lang/" + LANG + ".json").get("hash").getAsString();
		return get(http, String.format(ASSETS_URL, hash.substring(0, 2), hash));
	}

	private static JsonObject getJson(HttpClient http, String url) throws IOException, InterruptedException {
		return JsonParser.parseString(new String(get(http, url), StandardCharsets.UTF_8)).getAsJsonObject();
	}

	private static byte[] get(HttpClient http, String url) throws IOException, InterruptedException {
		HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).GET().build();
		HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
		if (response.statusCode() != 200) {
			throw new IOException("HTTP " + response.statusCode() + " " + url);
		}
		return response.body();
	}
}
