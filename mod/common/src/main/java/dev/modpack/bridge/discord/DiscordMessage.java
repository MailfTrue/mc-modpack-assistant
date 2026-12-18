package dev.modpack.bridge.discord;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Входящее сообщение из gateway (событие MESSAGE_CREATE), разобранное в то, что нужно боту.
 *
 * @param displayName ник на сервере (member.nick) или глобальное имя; пусто — username
 * @param reference   сообщение, на которое это — ответ (reply), или null
 * @param mentions    id упомянутых пользователей
 */
public record DiscordMessage(String id, String channelId, String guildId, String authorId, String authorName,
		String displayName, boolean fromBot, String content, List<Attachment> attachments, boolean sticker,
		Reference reference, Set<String> mentions) {

	public record Attachment(String url, String contentType, String filename) {
		public boolean isImage() {
			return contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("image/");
		}
	}

	public record Reference(String messageId, String authorId, String content) {
	}

	public static DiscordMessage parse(JsonObject d) {
		JsonObject author = d.has("author") && d.get("author").isJsonObject() ? d.getAsJsonObject("author") : new JsonObject();
		JsonObject member = d.has("member") && d.get("member").isJsonObject() ? d.getAsJsonObject("member") : new JsonObject();
		String nick = str(member, "nick");
		String display = nick != null ? nick : str(author, "global_name");
		List<Attachment> attachments = new ArrayList<>();
		if (d.has("attachments") && d.get("attachments").isJsonArray()) {
			for (JsonElement element : d.getAsJsonArray("attachments")) {
				JsonObject a = element.getAsJsonObject();
				attachments.add(new Attachment(str(a, "url"), str(a, "content_type"), str(a, "filename")));
			}
		}
		boolean sticker = d.has("sticker_items") && d.get("sticker_items").isJsonArray()
				&& d.getAsJsonArray("sticker_items").size() > 0;
		Reference reference = null;
		if (d.has("referenced_message") && d.get("referenced_message").isJsonObject()) {
			JsonObject ref = d.getAsJsonObject("referenced_message");
			JsonObject refAuthor = ref.has("author") && ref.get("author").isJsonObject() ? ref.getAsJsonObject("author")
					: new JsonObject();
			reference = new Reference(str(ref, "id"), str(refAuthor, "id"), str(ref, "content"));
		} else if (d.has("message_reference") && d.get("message_reference").isJsonObject()) {
			reference = new Reference(str(d.getAsJsonObject("message_reference"), "message_id"), null, null);
		}
		Set<String> mentions = new HashSet<>();
		if (d.has("mentions") && d.get("mentions").isJsonArray()) {
			JsonArray users = d.getAsJsonArray("mentions");
			for (JsonElement element : users) {
				String id = str(element.getAsJsonObject(), "id");
				if (id != null) {
					mentions.add(id);
				}
			}
		}
		String content = str(d, "content");
		return new DiscordMessage(str(d, "id"), str(d, "channel_id"), str(d, "guild_id"), str(author, "id"),
				str(author, "username"), display == null ? "" : display,
				author.has("bot") && author.get("bot").getAsBoolean(), content == null ? "" : content,
				List.copyOf(attachments), sticker, reference, Set.copyOf(mentions));
	}

	/** Как показать автора: ник на сервере, иначе username. */
	public String label() {
		if (displayName != null && !displayName.isBlank()) {
			return displayName;
		}
		return authorName == null || authorName.isBlank() ? "?" : authorName;
	}

	public boolean mentions(String userId) {
		return userId != null && mentions.contains(userId);
	}

	public List<Attachment> images() {
		List<Attachment> out = new ArrayList<>();
		for (Attachment a : attachments) {
			if (a.isImage()) {
				out.add(a);
			}
		}
		return out;
	}

	static String str(JsonObject o, String key) {
		return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : null;
	}
}
