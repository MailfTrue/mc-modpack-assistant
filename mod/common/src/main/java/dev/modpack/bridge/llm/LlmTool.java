package dev.modpack.bridge.llm;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * Инструмент, который модель может вызвать: имя, описание, JSON-схема входа и сам вызов.
 * Не зависит от провайдера LLM — провайдер переводит схему в свой формат.
 */
public interface LlmTool {
	String name();

	String description();

	/** JSON Schema объекта входа ({"type":"object","properties":{...},"required":[...]}). */
	JsonObject inputSchema();

	/** Вызывается в рабочем потоке LLM (не в серверном). Любое исключение уйдёт модели как ошибка инструмента. */
	String call(JsonObject input) throws Exception;

	@FunctionalInterface
	interface Body {
		String call(JsonObject input) throws Exception;
	}

	static LlmTool of(String name, String description, JsonObject schema, Body body) {
		return new LlmTool() {
			@Override
			public String name() {
				return name;
			}

			@Override
			public String description() {
				return description;
			}

			@Override
			public JsonObject inputSchema() {
				return schema;
			}

			@Override
			public String call(JsonObject input) throws Exception {
				return body.call(input);
			}
		};
	}

	/** Маленький конструктор схем: {@code Schema.object().string("query", "что искать").required("query").build()}. */
	final class Schema {
		private final JsonObject properties = new JsonObject();
		private final JsonArray required = new JsonArray();

		private Schema() {
		}

		public static Schema object() {
			return new Schema();
		}

		public Schema string(String name, String description) {
			return property(name, "string", description, null);
		}

		public Schema integer(String name, String description, Integer min, Integer max) {
			JsonObject json = new JsonObject();
			if (min != null) {
				json.addProperty("minimum", min);
			}
			if (max != null) {
				json.addProperty("maximum", max);
			}
			return property(name, "integer", description, json);
		}

		public Schema enumeration(String name, String description, String... values) {
			JsonArray array = new JsonArray();
			for (String value : values) {
				array.add(value);
			}
			JsonObject json = new JsonObject();
			json.add("enum", array);
			return property(name, "string", description, json);
		}

		private Schema property(String name, String type, String description, JsonObject extra) {
			JsonObject json = extra != null ? extra : new JsonObject();
			json.addProperty("type", type);
			if (description != null && !description.isEmpty()) {
				json.addProperty("description", description);
			}
			properties.add(name, json);
			return this;
		}

		public Schema required(String... names) {
			for (String name : names) {
				required.add(name);
			}
			return this;
		}

		public JsonObject build() {
			JsonObject json = new JsonObject();
			json.addProperty("type", "object");
			json.add("properties", properties);
			if (!required.isEmpty()) {
				json.add("required", required);
			}
			return json;
		}
	}

	/** Строковый аргумент инструмента (пусто, если нет или не строка). */
	static String string(JsonObject input, String key) {
		return input != null && input.has(key) && input.get(key).isJsonPrimitive() ? input.get(key).getAsString() : "";
	}

	static int integer(JsonObject input, String key, int fallback) {
		try {
			return input != null && input.has(key) && input.get(key).isJsonPrimitive() ? input.get(key).getAsInt() : fallback;
		} catch (RuntimeException e) {
			return fallback;
		}
	}
}
