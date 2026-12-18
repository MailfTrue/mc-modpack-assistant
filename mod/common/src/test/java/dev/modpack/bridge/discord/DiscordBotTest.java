package dev.modpack.bridge.discord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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

/** Маршрутизация по каналам, нарезка ответов, лимит частоты и статус — на Discord API без сети. */
class DiscordBotTest {
	/** Запрос к API: метод, путь и тело. */
	record Call(String method, String path, JsonObject body) {
		String channel() {
			return path.split("/")[2];
		}

		String content() {
			return body == null ? null : body.get("content").getAsString();
		}

		String replyTo() {
			return body != null && body.has("message_reference")
					? body.getAsJsonObject("message_reference").get("message_id").getAsString() : null;
		}
	}

	/** Discord API без сети: первые failFirst отправок — 429, потом успех; помнит все вызовы. */
	static class FakeApi extends DiscordApi {
		int ids = 1000;
		int failFirst;
		final List<Call> calls = new ArrayList<>();
		final Set<String> missing = new HashSet<>();

		@Override
		protected JsonElement call(String method, String path, JsonObject body, Duration timeout) throws IOException {
			calls.add(new Call(method, path, body));
			if (path.endsWith("/messages") && method.equals("POST")) {
				if (failFirst > 0) {
					failFirst--;
					throw new ApiException(429, 0, "You are being rate limited.", 0.01);
				}
				JsonObject message = new JsonObject();
				message.addProperty("id", Integer.toString(ids++));
				return message;
			}
			if (method.equals("PATCH")) {
				String id = path.substring(path.lastIndexOf('/') + 1);
				if (missing.contains(id)) {
					throw new ApiException(404, 10008, "Unknown Message", 0);
				}
				return new JsonObject();
			}
			return JsonNull.INSTANCE;
		}

		List<Call> posts(String channel) {
			List<Call> out = new ArrayList<>();
			for (Call c : calls) {
				if (c.method().equals("POST") && c.path().equals("/channels/" + channel + "/messages")) {
					out.add(c);
				}
			}
			return out;
		}
	}

	static final DiscordBot.Channels ALL = new DiscordBot.Channels("E", "C", "A", "S");
	final List<String> relayed = new ArrayList<>();

	private DiscordBot bot(FakeApi api, DiscordBot.Channels channels) {
		DiscordBot.chunkPauseMillis = 0;
		DiscordBot bot = new DiscordBot(api, "token", null, null, () -> "sys",
				new DiscordBot.Settings(channels, 5, "Pack"), null, (from, text) -> relayed.add(from + ": " + text));
		bot.setBotUserId("BOT");
		return bot;
	}

	private static DiscordMessage message(String id, String channel, String author, String content) {
		return new DiscordMessage(id, channel, "G", author, author.toLowerCase(), author, false, content, List.of(), false,
				null, Set.of());
	}

	@Test
	void eventsAndChatGoToTheirChannels() {
		FakeApi api = new FakeApi();
		DiscordBot bot = bot(api, ALL);
		bot.onEvent(ServerEvent.player("join", "Vasya"), true);
		bot.onEvent(ServerEvent.chat("Vasya", "всем привет"), true);
		bot.onEvent(ServerEvent.death("Vasya", "Vasya fell"), false); // выключено в config.events
		bot.onEvent(ServerEvent.of("server_started"), true);
		bot.stop(); // дождаться очереди отправки
		assertEquals(List.of("➕ **Vasya** зашёл на сервер", "🟢 Сервер запущен"), api.posts("E").stream().map(Call::content).toList());
		assertEquals(List.of("💬 **Vasya**: всем привет"), api.posts("C").stream().map(Call::content).toList());
		assertTrue(api.posts("A").isEmpty());
		// Упоминания в тексте никого не пингуют.
		JsonObject allowed = api.calls.get(0).body().getAsJsonObject("allowed_mentions");
		assertEquals(0, allowed.getAsJsonArray("parse").size());
	}

	@Test
	void disabledChannelsDropTheirStreams() {
		FakeApi api = new FakeApi();
		DiscordBot bot = bot(api, new DiscordBot.Channels("", "C", "", ""));
		bot.onEvent(ServerEvent.player("join", "Vasya"), true);
		bot.onEvent(ServerEvent.chat("Vasya", "hi"), true);
		bot.mirrorGameQuestion("Vasya", "как?", "так", "s1");
		bot.stop();
		assertEquals(1 + 2, api.posts("C").size(), "чат, копия вопроса и ответ — в chat, раз ai пуст");
		assertEquals(3, api.calls.size(), "событие join некуда слать");
		assertEquals("🎮 **Vasya** спросил в игре: *как?*", api.posts("C").get(1).content());
		assertEquals("1001", api.posts("C").get(2).replyTo(), "ответ — reply на копию вопроса");
		assertEquals("s1", bot.sessionFor("C", "1002"));
	}

	@Test
	void routing() {
		FakeApi api = new FakeApi();
		DiscordBot bot = bot(api, ALL);
		assertEquals(DiscordBot.Route.QUESTION, bot.route(message("1", "A", "Vasya", "как скрафтить?")));
		assertEquals(DiscordBot.Route.RELAY, bot.route(message("2", "C", "Vasya", "всем привет")));
		assertEquals(DiscordBot.Route.QUESTION, bot.route(message("3", "C", "Vasya", "!ai как скрафтить?")));
		assertEquals(DiscordBot.Route.QUESTION, bot.route(message("4", "C", "Vasya", "/ai как?")));
		assertEquals(DiscordBot.Route.ONLINE, bot.route(message("5", "E", "Vasya", "!online")));
		assertEquals(DiscordBot.Route.HELP, bot.route(message("6", "S", "Vasya", "!help")));
		assertEquals(DiscordBot.Route.IGNORE, bot.route(message("7", "X", "Vasya", "!ai в чужом канале")));
		assertEquals(DiscordBot.Route.IGNORE, bot.route(message("8", "E", "Vasya", "болтовня в канале событий")));
		DiscordMessage mention = new DiscordMessage("9", "C", "G", "u", "vasya", "Vasya", false, "<@BOT> что это?",
				List.of(), false, null, Set.of("BOT"));
		assertEquals(DiscordBot.Route.QUESTION, bot.route(mention));
		assertEquals("что это?", bot.questionText(mention));
		assertEquals("как скрафтить?", bot.questionText(message("3", "C", "Vasya", "!ai как скрафтить?")));

		bot.sendAnswer("C", "q", "ответ", "sess");
		DiscordMessage replyToAnswer = new DiscordMessage("10", "C", "G", "u", "vasya", "Vasya", false, "а подробнее?",
				List.of(), false, new DiscordMessage.Reference("1000", "BOT", "ответ"), Set.of());
		assertEquals(DiscordBot.Route.QUESTION, bot.route(replyToAnswer));
		DiscordMessage replyToOther = new DiscordMessage("11", "C", "G", "u", "vasya", "Vasya", false, "согласен",
				List.of(), false, new DiscordMessage.Reference("5", "OTHER", "..."), Set.of());
		assertEquals(DiscordBot.Route.RELAY, bot.route(replyToOther));

		DiscordBot noAi = bot(new FakeApi(), new DiscordBot.Channels("E", "C", "", ""));
		assertEquals(DiscordBot.Route.RELAY, noAi.route(message("12", "C", "Vasya", "просто чат")));
		assertEquals(DiscordBot.Route.QUESTION, noAi.route(message("13", "C", "Vasya", "!ai вопрос")));
		assertNull(DiscordBot.command("текст !ai не в начале"));
		assertEquals("online", DiscordBot.command("!ONLINE"));
	}

	@Test
	void longAnswerIsChunkedFirstChunkRepliesAndSessionRemembered() {
		FakeApi api = new FakeApi();
		api.failFirst = 1; // первая отправка упрётся в лимит частоты и повторится
		DiscordBot bot = bot(api, ALL);
		bot.sendAnswer("A", "q1", "абзац\n\n".repeat(800), "sess");
		List<Call> posts = api.posts("A");
		assertTrue(posts.size() > 2, String.valueOf(posts.size()));
		assertEquals("q1", posts.get(1).replyTo(), "после 429 тот же первый кусок ушёл как reply");
		assertEquals("q1", posts.get(0).replyTo());
		for (int i = 2; i < posts.size(); i++) {
			assertNull(posts.get(i).replyTo());
			assertTrue(posts.get(i).content().length() <= DiscordFormat.LIMIT);
		}
		for (int id = 1000; id < 1000 + posts.size() - 1; id++) {
			assertEquals("sess", bot.sessionFor("A", Integer.toString(id)));
		}
	}

	@Test
	void incomingMessagesRelayedOrAnswered() {
		FakeApi api = new FakeApi();
		DiscordBot bot = bot(api, ALL);
		bot.onMessage(message("1", "C", "Вася", "всем привет"));
		bot.onMessage(new DiscordMessage("2", "C", "G", "u", "petya", "", false, "смотри",
				List.of(new DiscordMessage.Attachment("https://cdn.discordapp.com/a.png", "image/png", "a.png")), false, null, Set.of()));
		bot.onMessage(new DiscordMessage("3", "C", "G", "BOT", "bot", "Bot", true, "своё же", List.of(), false, null, Set.of()));
		bot.onMessage(message("4", "C", "Вася", "!help"));
		bot.onMessage(message("5", "A", "Вася", "как скрафтить?"));
		bot.onMessage(message("6", "E", "Вася", "!online"));
		bot.stop();
		assertEquals(List.of("Вася: всем привет", "petya: [фото] смотри"), relayed);
		List<Call> inC = api.posts("C");
		assertEquals(1, inC.size());
		assertTrue(inC.get(0).content().contains("помощник по сборке **Pack**"));
		assertEquals("4", inC.get(0).replyTo());
		assertTrue(api.posts("A").get(0).content().contains("ИИ не настроен"));
		assertEquals("🔴 Сервер офлайн", api.posts("E").get(0).content());
		assertNull(DiscordBot.relayText(message("7", "C", "x", "   ")));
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
	void statusBoardPostsPinsThenEditsAndSurvivesRestart(@TempDir Path tmp) {
		FakeApi api = new FakeApi();
		StatusBoard board = DiscordStatus.board(api, "S", true, tmp, "Pack", "mc.example.com", "https://panel", live(List.of("Steve")));
		board.start();
		assertEquals(1, api.posts("S").size());
		assertTrue(api.posts("S").get(0).content().contains("запускается"));
		JsonObject button = api.posts("S").get(0).body().getAsJsonArray("components").get(0).getAsJsonObject()
				.getAsJsonArray("components").get(0).getAsJsonObject();
		assertEquals("https://panel", button.get("url").getAsString());
		assertEquals("PUT", api.calls.get(1).method());
		assertEquals("/channels/S/pins/1000", api.calls.get(1).path());

		board.refresh();
		Call edit = api.calls.get(api.calls.size() - 1);
		assertEquals("PATCH", edit.method());
		assertEquals("/channels/S/messages/1000", edit.path());
		assertEquals("🟢 **Сервер онлайн**\n👥 Игроки 1/10: Steve\n🌐 Адрес: `mc.example.com`\n🧩 Pack", edit.content());
		int calls = api.calls.size();
		board.refresh();
		assertEquals(calls, api.calls.size(), "без изменений — без правок");
		board.stop(true);
		assertTrue(api.calls.get(api.calls.size() - 1).content().contains("выключен"));
		assertEquals(1, api.posts("S").size());

		// После перезапуска сервера правим то же сообщение; если его удалили — шлём новое.
		StatusBoard again = DiscordStatus.board(api, "S", false, tmp, "", "", "", null);
		again.start();
		assertEquals(1, api.posts("S").size());
		assertEquals("/channels/S/messages/1000", api.calls.get(api.calls.size() - 1).path());
		again.stop(false);
		api.missing.add("1000");
		StatusBoard third = DiscordStatus.board(api, "S", false, tmp, "", "", "", null);
		third.start();
		assertEquals(2, api.posts("S").size());
		assertEquals("POST", api.calls.get(api.calls.size() - 1).method(), "без закрепления — PUT нет");
		third.stop(false);
	}

	@Test
	void rateLimitRouteKeysAndRetryGiveUp() throws Exception {
		assertEquals("POST /channels/123456789012345678/messages", DiscordApi.route("POST", "/channels/123456789012345678/messages"));
		assertEquals("PATCH /channels/123456789012345678/messages/{id}",
				DiscordApi.route("PATCH", "/channels/123456789012345678/messages/987654321098765432"));
		assertEquals("GET /gateway/bot", DiscordApi.route("GET", "/gateway/bot"));
		FakeApi api = new FakeApi();
		api.failFirst = DiscordBot.SEND_ATTEMPTS + 1;
		DiscordBot bot = bot(api, ALL);
		assertNull(bot.send("E", "x", null), "после всех попыток — null, без исключения");
		assertEquals(DiscordBot.SEND_ATTEMPTS, api.calls.size());
		DiscordBot.Channels c = DiscordBot.Channels.of(parseChannels("{\"events\": \" 1 \", \"chat\": null}"));
		assertEquals("1", c.events());
		assertEquals("", c.chat());
		assertEquals("", c.aiTarget());
		assertFalse(c.isEmpty());
	}

	private static dev.modpack.bridge.BridgeConfig.Discord.Channels parseChannels(String json) {
		return new com.google.gson.Gson().fromJson(JsonParser.parseString(json), dev.modpack.bridge.BridgeConfig.Discord.Channels.class);
	}
}
