package dev.modpack.bridge.telegram;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TelegramBotTest {
	/** sendMessage: первые failFirst вызовов — 429, потом успех; запоминает (reply_to, id, text). */
	static class FakeApi extends TelegramApi {
		int ids = 100;
		int failFirst;
		final List<Object[]> sent = new ArrayList<>();

		@Override
		protected JsonElement call(String method, JsonObject body, Duration timeout) throws IOException {
			if (!method.equals("sendMessage")) {
				throw new ApiException(400, "unexpected " + method, 0);
			}
			if (failFirst > 0) {
				failFirst--;
				throw new ApiException(429, "Too Many Requests: retry after 0", 0);
			}
			Integer replyTo = body.has("reply_parameters")
					? body.getAsJsonObject("reply_parameters").get("message_id").getAsInt() : null;
			int id = ids++;
			sent.add(new Object[] {replyTo, id, body.get("text").getAsString(), body.has("parse_mode")});
			JsonObject message = new JsonObject();
			message.addProperty("message_id", id);
			return message;
		}
	}

	private static TelegramBot bot(FakeApi api) {
		TelegramBot.chunkPauseMillis = 0;
		return new TelegramBot(api, null, () -> "sys",
				new TelegramBot.Settings(Set.of(-1L), -1L, 5, "Pack"), null, null);
	}

	@Test
	void longAnswerIsReplyChainWithSession() {
		FakeApi api = new FakeApi();
		api.failFirst = 1; // первая отправка упрётся в лимит частоты и повторится
		TelegramBot bot = bot(api);
		bot.sendAnswer(-1, 10, "абзац\n\n".repeat(1500), "sess", true);
		assertTrue(api.sent.size() > 1);
		assertEquals(10, api.sent.get(0)[0]);
		for (int i = 1; i < api.sent.size(); i++) {
			assertEquals(api.sent.get(i - 1)[1], api.sent.get(i)[0]); // каждая часть — reply на предыдущую
		}
		for (Object[] s : api.sent) {
			assertEquals("sess", bot.sessionFor(-1, (Integer) s[1]));
		}
	}

	@Test
	void htmlRejectedFallsBackToPlainText() {
		FakeApi api = new FakeApi() {
			@Override
			protected JsonElement call(String method, JsonObject body, Duration timeout) throws IOException {
				if (body.has("parse_mode")) {
					throw new ApiException(400, "Bad Request: can't parse entities", 0);
				}
				return super.call(method, body, timeout);
			}
		};
		TelegramBot bot = bot(api);
		bot.sendAnswer(-1, 10, "**жирный** и <тег>", "s", true);
		assertEquals(1, api.sent.size());
		assertEquals("жирный и <тег>", api.sent.get(0)[2]);
		assertEquals(false, api.sent.get(0)[3]);
	}

	@Test
	void commandsAndRelayText() {
		TelegramBot bot = bot(new FakeApi());
		assertEquals("ai", bot.command("/ai как сделать"));
		assertEquals("chatid", bot.command("/chatid"));
		assertNull(bot.command("просто текст"));
		JsonObject photo = JsonParser.parseString("{\"caption\": \"смотри\", \"photo\": [{\"file_id\": \"f\"}]}").getAsJsonObject();
		assertEquals("[фото] смотри", TelegramBot.relayText(photo));
		JsonObject sticker = JsonParser.parseString("{\"sticker\": {\"emoji\": \"😀\"}}").getAsJsonObject();
		assertEquals("[стикер 😀]", TelegramBot.relayText(sticker));
		assertNull(TelegramBot.relayText(JsonParser.parseString("{\"text\": \"  \"}").getAsJsonObject()));
	}

	@Test
	void chatIdAnsweredAnywhereOthersOnlyInAllowedChats() {
		FakeApi api = new FakeApi();
		TelegramBot bot = bot(api);
		bot.onMessage(JsonParser.parseString(
				"{\"message_id\": 1, \"chat\": {\"id\": -999, \"type\": \"group\"}, \"from\": {\"id\": 7, \"first_name\": \"A\"}, \"text\": \"/chatid\"}")
				.getAsJsonObject());
		bot.onMessage(JsonParser.parseString(
				"{\"message_id\": 2, \"chat\": {\"id\": -999, \"type\": \"group\"}, \"from\": {\"id\": 7, \"first_name\": \"A\"}, \"text\": \"/help\"}")
				.getAsJsonObject());
		bot.onMessage(JsonParser.parseString(
				"{\"message_id\": 3, \"chat\": {\"id\": -1, \"type\": \"group\"}, \"from\": {\"id\": 7, \"first_name\": \"A\"}, \"text\": \"/help\"}")
				.getAsJsonObject());
		bot.onMessage(JsonParser.parseString(
				"{\"message_id\": 4, \"chat\": {\"id\": -1, \"type\": \"group\"}, \"from\": {\"id\": 7, \"first_name\": \"A\"}, \"text\": \"/ai вопрос\"}")
				.getAsJsonObject());
		bot.stop(); // дождаться очереди отправки
		assertEquals(3, api.sent.size());
		assertTrue(((String) api.sent.get(0)[2]).contains("-999"));
		assertTrue(((String) api.sent.get(1)[2]).contains("помощник по сборке <b>Pack</b>"));
		assertTrue(((String) api.sent.get(2)[2]).contains("ИИ не настроен"));
	}
}
