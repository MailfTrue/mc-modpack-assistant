package dev.modpack.bridge.telegram;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import dev.modpack.bridge.knowledge.LiveServer;
import dev.modpack.bridge.notify.ServerEvent;
import dev.modpack.bridge.notify.StatusBoard;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EventsAndStatusTest {
	@Test
	void joinEscapesName() {
		assertEquals("➕ <b>&lt;Vasya&gt;</b> зашёл на сервер", Events.format(ServerEvent.player("join", "<Vasya>")));
	}

	@Test
	void deathUsesGameMessage() {
		assertEquals("💀 Vasya was slain by Zombie", Events.format(ServerEvent.death("Vasya", "Vasya was slain by Zombie")));
		assertEquals("💀 Vasya умер", Events.format(ServerEvent.death("Vasya", "")));
	}

	@Test
	void advancement() {
		assertEquals("🏅 <b>Vasya</b> получил достижение <b>[Diamonds!]</b>\n<i>Acquire diamonds</i>",
				Events.format(ServerEvent.advancement("Vasya", "Diamonds!", "Acquire diamonds", "task")));
		assertTrue(Events.format(ServerEvent.advancement("V", "T", "", "challenge")).startsWith("🏆"));
	}

	@Test
	void emptyChatAndUnknownSkipped() {
		assertNull(Events.format(ServerEvent.chat("Vasya", "  ")));
		assertNull(Events.format(ServerEvent.of("something")));
		assertEquals("🟢 Сервер запущен", Events.format(ServerEvent.of("server_started")));
	}

	@Test
	void renderOnlineWithPlayers() {
		String text = StatusBoard.render(new StatusBoard.ServerState(StatusBoard.Phase.ONLINE, List.of("zed", "Alice"), 20),
				"Pack <1>", "mc.example.com", TelegramFormat.MARKUP);
		assertEquals(List.of("🟢 <b>Сервер онлайн</b>", "👥 Игроки 2/20: Alice, zed",
				"🌐 Адрес: <code>mc.example.com</code>", "🧩 Pack &lt;1&gt;"), List.of(text.split("\n")));
		assertTrue(StatusBoard.render(new StatusBoard.ServerState(StatusBoard.Phase.ONLINE, List.of(), 20), "", "", TelegramFormat.MARKUP)
				.contains("👥 Игроки 0/20 — никого"));
		assertEquals("🔴 <b>Сервер выключен</b>", StatusBoard.render(StatusBoard.ServerState.offline(), "", "", TelegramFormat.MARKUP));
		assertEquals("🟡 <b>Сервер запускается…</b>", StatusBoard.render(StatusBoard.ServerState.starting(), "", "", TelegramFormat.MARKUP));
	}

	@Test
	void keyboardOnlyWithUrl() {
		assertNull(TelegramStatus.keyboard(""));
		JsonObject button = TelegramStatus.keyboard("https://example.com").getAsJsonArray("inline_keyboard")
				.get(0).getAsJsonArray().get(0).getAsJsonObject();
		assertEquals("Открыть панель", button.get("text").getAsString());
		assertEquals("https://example.com", button.get("url").getAsString());
	}

	/** Telegram API без сети: запоминает отправленное, правки и закрепления. */
	static final class FakeApi extends TelegramApi {
		static int ids = 500;
		final List<String> sent = new ArrayList<>();
		final List<int[]> edited = new ArrayList<>();
		final List<String> editedText = new ArrayList<>();
		final List<Integer> pinned = new ArrayList<>();
		final Set<Integer> missing = new HashSet<>();

		@Override
		protected JsonElement call(String method, JsonObject body, Duration timeout) throws IOException {
			switch (method) {
				case "sendMessage" -> {
					sent.add(body.get("text").getAsString());
					JsonObject message = new JsonObject();
					message.addProperty("message_id", ids++);
					message.addProperty("chat_id", body.get("chat_id").getAsLong());
					return message;
				}
				case "editMessageText" -> {
					int id = body.get("message_id").getAsInt();
					if (missing.contains(id)) {
						throw new ApiException(400, "Bad Request: message to edit not found", 0);
					}
					edited.add(new int[] {id});
					editedText.add(body.get("text").getAsString());
					return new JsonPrimitive(true);
				}
				case "pinChatMessage" -> {
					pinned.add(body.get("message_id").getAsInt());
					return new JsonPrimitive(true);
				}
				default -> throw new ApiException(400, "unexpected " + method, 0);
			}
		}
	}

	static LiveServer live(List<String> players) {
		return new LiveServer() {
			@Override
			public boolean connected() {
				return true;
			}

			@Override
			public List<String> online() {
				return players;
			}

			@Override
			public int maxPlayers() {
				return 10;
			}

			@Override
			public JsonObject inventory(String player) {
				return new JsonObject();
			}

			@Override
			public JsonObject meStorage(String player) {
				return new JsonObject();
			}

			@Override
			public JsonObject nearbyContainers(String player) {
				return new JsonObject();
			}

			@Override
			public int highlight(String player, List<String> positions) {
				return 0;
			}
		};
	}

	@Test
	void postsPinsOnceThenEdits(@TempDir Path tmp) {
		FakeApi api = new FakeApi();
		StatusBoard board = TelegramStatus.board(api, -1, tmp, "", "", "", live(List.of("Steve")));
		board.start();
		assertEquals(1, api.sent.size());
		assertTrue(api.sent.get(0).contains("запускается"));
		assertEquals(1, api.pinned.size());
		int messageId = api.pinned.get(0);

		board.refresh(); // до server_started остаёмся в «запускается»? нет: refresh показывает онлайн, как в Python
		assertEquals(messageId, api.edited.get(api.edited.size() - 1)[0]);
		assertEquals(StatusBoard.render(new StatusBoard.ServerState(StatusBoard.Phase.ONLINE, List.of("Steve"), 10), "", "", TelegramFormat.MARKUP),
				api.editedText.get(api.editedText.size() - 1));
		int edits = api.edited.size();
		board.refresh();
		assertEquals(edits, api.edited.size(), "без изменений — без правок");

		board.stop(true);
		assertTrue(api.editedText.get(api.editedText.size() - 1).contains("выключен"));
		assertEquals(1, api.sent.size()); // без новых сообщений: только правки

		// После перезапуска сервера правим то же сообщение, а не шлём новое.
		StatusBoard again = TelegramStatus.board(api, -1, tmp, "", "", "", live(List.of()));
		again.start();
		assertEquals(1, api.sent.size());
		assertEquals(messageId, api.edited.get(api.edited.size() - 1)[0]);
		again.stop(false);
	}

	@Test
	void repostsWhenMessageDeleted(@TempDir Path tmp) {
		FakeApi api = new FakeApi();
		StatusBoard board = TelegramStatus.board(api, -1, tmp, "", "", "", null);
		board.start();
		board.stop(false);
		api.missing.add(api.pinned.get(0));
		StatusBoard again = TelegramStatus.board(api, -1, tmp, "", "", "", null);
		again.start();
		assertEquals(2, api.sent.size());
		assertEquals(2, api.pinned.size());
		again.stop(false);
	}
}
