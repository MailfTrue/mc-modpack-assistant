package dev.modpack.bridge.discord;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.modpack.bridge.knowledge.LiveServer;
import dev.modpack.bridge.notify.StatusBoard;
import java.io.IOException;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Сообщение со статусом сервера в канале status Discord: бот его редактирует и, если разрешено, закрепляет. */
public final class DiscordStatus implements StatusBoard.Target {
	private static final Logger LOG = LoggerFactory.getLogger("modpack-bridge/status");
	/** id сообщения переживает перезапуски — иначе каждый старт сервера плодил бы новое. */
	public static final String STATE_FILE = "modpack-bridge/status-message-discord.json";

	private final DiscordApi api;
	private final String channelId;
	private final boolean pin;
	private final String pack;
	private final String address;
	private final String panelUrl;

	public DiscordStatus(DiscordApi api, String channelId, boolean pin, String pack, String address, String panelUrl) {
		this.api = api;
		this.channelId = channelId;
		this.pin = pin;
		this.pack = pack == null ? "" : pack;
		this.address = address == null ? "" : address;
		this.panelUrl = panelUrl == null ? "" : panelUrl;
	}

	public static StatusBoard board(DiscordApi api, String channelId, boolean pin, Path serverDir, String pack,
			String address, String panelUrl, LiveServer live) {
		return new StatusBoard(new DiscordStatus(api, channelId, pin, pack, address, panelUrl), channelId,
				serverDir.resolve(STATE_FILE), live);
	}

	@Override
	public String render(StatusBoard.ServerState state) {
		return StatusBoard.render(state, pack, address, DiscordFormat.MARKUP);
	}

	@Override
	public String post(String text) throws IOException, InterruptedException {
		JsonObject message = api.createMessage(channelId, text, null, components());
		String id = message.get("id").getAsString();
		if (pin) {
			try {
				api.pinMessage(channelId, id);
			} catch (DiscordApi.ApiException e) {
				LOG.warn("статус: не удалось закрепить сообщение в Discord (нужно право Manage Messages): {}", e.description);
			}
		}
		return id;
	}

	@Override
	public boolean edit(String messageId, String text) throws IOException, InterruptedException {
		try {
			api.editMessage(channelId, messageId, text, components());
		} catch (DiscordApi.ApiException e) {
			if (e.isNotFound()) {
				return false;
			}
			throw e;
		}
		return true;
	}

	@Override
	public String describe(Exception e) {
		return DiscordApi.describe(e);
	}

	private JsonArray components() {
		return panelUrl.isEmpty() ? null : DiscordApi.linkButton("Открыть панель", panelUrl);
	}
}
