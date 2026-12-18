package dev.modpack.bridge.telegram;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.modpack.bridge.knowledge.LiveServer;
import dev.modpack.bridge.notify.StatusBoard;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Закреплённое сообщение со статусом сервера в чате событий Telegram. */
public final class TelegramStatus implements StatusBoard.Target {
	private static final Logger LOG = LoggerFactory.getLogger("modpack-bridge/status");
	/** id закреплённого сообщения переживает перезапуски — иначе каждый старт сервера плодил бы новое. */
	public static final String STATE_FILE = "modpack-bridge/status-message.json";

	private final TelegramApi api;
	private final long chatId;
	private final String pack;
	private final String address;
	private final String panelUrl;

	public TelegramStatus(TelegramApi api, long chatId, String pack, String address, String panelUrl) {
		this.api = api;
		this.chatId = chatId;
		this.pack = pack == null ? "" : pack;
		this.address = address == null ? "" : address;
		this.panelUrl = panelUrl == null ? "" : panelUrl;
	}

	public static StatusBoard board(TelegramApi api, long chatId, Path serverDir, String pack, String address,
			String panelUrl, LiveServer live) {
		return new StatusBoard(new TelegramStatus(api, chatId, pack, address, panelUrl), Long.toString(chatId),
				serverDir.resolve(STATE_FILE), live);
	}

	public static JsonObject keyboard(String panelUrl) {
		if (panelUrl == null || panelUrl.isEmpty()) {
			return null;
		}
		JsonObject button = new JsonObject();
		button.addProperty("text", "Открыть панель");
		button.addProperty("url", panelUrl);
		JsonArray row = new JsonArray();
		row.add(button);
		JsonArray rows = new JsonArray();
		rows.add(row);
		JsonObject markup = new JsonObject();
		markup.add("inline_keyboard", rows);
		return markup;
	}

	@Override
	public String render(StatusBoard.ServerState state) {
		return StatusBoard.render(state, pack, address, TelegramFormat.MARKUP);
	}

	@Override
	public String post(String text) throws IOException, InterruptedException {
		JsonObject message = api.sendMessage(chatId, text, "HTML", null, true, keyboard(panelUrl));
		int messageId = message.get("message_id").getAsInt();
		try {
			api.pinChatMessage(chatId, messageId);
		} catch (TelegramApi.ApiException e) {
			LOG.warn("статус: не удалось закрепить (нужны права админа «закреплять сообщения»): {}", e.description);
		}
		return Integer.toString(messageId);
	}

	@Override
	public boolean edit(String messageId, String text) throws IOException, InterruptedException {
		try {
			api.editMessageText(chatId, Integer.parseInt(messageId), text, keyboard(panelUrl));
		} catch (TelegramApi.ApiException e) {
			if (e.isBadRequest()) {
				String d = e.description.toLowerCase(Locale.ROOT);
				if (d.contains("not modified")) {
					return true;
				}
				if (d.contains("not found") || d.contains("can't be edited")) {
					return false;
				}
			}
			throw e;
		}
		return true;
	}

	@Override
	public String describe(Exception e) {
		return TelegramApi.describe(e);
	}
}
