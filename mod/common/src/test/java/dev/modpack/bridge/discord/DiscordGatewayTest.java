package dev.modpack.bridge.discord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Протокол gateway на записанных payload: без сети, транспорт подменён. */
class DiscordGatewayTest {
	static final String TOKEN = "Xfake-token-for-tests-only.aaaaa.not-a-real-discord-token-value";

	/** Соединение, которое помнит отправленное и закрытия. */
	static final class FakeSocket implements DiscordGateway.Socket {
		final List<JsonObject> sent = new ArrayList<>();
		Integer closedWith;

		@Override
		public void send(String text) {
			sent.add(JsonParser.parseString(text).getAsJsonObject());
		}

		@Override
		public void close(int code, String reason) {
			closedWith = code;
		}

		int lastOp() {
			return sent.get(sent.size() - 1).get("op").getAsInt();
		}
	}

	/** Каждое подключение — новый FakeSocket; connected отпускает тест. */
	static final class FakeConnector implements DiscordGateway.Connector {
		final List<String> urls = new ArrayList<>();
		final List<FakeSocket> sockets = new ArrayList<>();

		@Override
		public DiscordGateway.Socket connect(String url, DiscordGateway gateway) {
			urls.add(url);
			FakeSocket s = new FakeSocket();
			sockets.add(s);
			return s;
		}

		FakeSocket last() {
			return sockets.get(sockets.size() - 1);
		}

		int seen;

		/** Ждёт следующего подключения (и пока gateway его запомнит). */
		void awaitNext(DiscordGateway gateway) throws InterruptedException {
			long deadline = System.currentTimeMillis() + 5000;
			while (sockets.size() <= seen || !gateway.connected()) {
				assertTrue(System.currentTimeMillis() < deadline, "gateway не переподключился");
				Thread.sleep(5);
			}
			seen = sockets.size();
		}
	}

	final List<DiscordMessage> received = new ArrayList<>();
	final List<String> ready = new ArrayList<>();
	FakeConnector connector;
	DiscordGateway gateway;

	@BeforeEach
	void setUp() throws Exception {
		DiscordGateway.reconnectBaseMillis = 1;
		DiscordGateway.heartbeatTimer = false;
		connector = new FakeConnector();
		gateway = new DiscordGateway(TOKEN, () -> "wss://gateway.discord.gg", new DiscordGateway.Listener() {
			@Override
			public void onReady(String userId, String username) {
				ready.add(userId + "/" + username);
			}

			@Override
			public void onMessage(DiscordMessage message) {
				received.add(message);
			}
		}, connector);
		gateway.start();
		connector.awaitNext(gateway);
	}

	@AfterEach
	void tearDown() {
		gateway.stop();
		DiscordGateway.reconnectBaseMillis = 1000;
		DiscordGateway.heartbeatTimer = true;
	}

	static String fixture(String name) throws IOException {
		try (InputStream in = DiscordGatewayTest.class.getResourceAsStream("/discord/" + name + ".json")) {
			assertNotNull(in, name);
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	private void feed(FakeSocket s, String... names) throws IOException {
		for (String name : names) {
			gateway.onText(s, fixture(name));
		}
	}

	@Test
	void helloThenIdentifyWithIntentsAndReady() throws Exception {
		FakeSocket s = connector.last();
		assertEquals("wss://gateway.discord.gg?v=10&encoding=json", connector.urls.get(0));
		feed(s, "hello");
		assertEquals(1, s.sent.size());
		JsonObject identify = s.sent.get(0);
		assertEquals(2, identify.get("op").getAsInt());
		JsonObject d = identify.getAsJsonObject("d");
		assertEquals(TOKEN, d.get("token").getAsString());
		assertEquals(DiscordGateway.INTENTS, d.get("intents").getAsInt());
		assertEquals(1 + 512 + 32768, DiscordGateway.INTENTS, "GUILDS + GUILD_MESSAGES + MESSAGE_CONTENT");
		assertEquals("modpack-bridge", d.getAsJsonObject("properties").get("browser").getAsString());

		feed(s, "ready");
		assertEquals("a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6", gateway.sessionId());
		assertEquals(1, gateway.seq());
		assertEquals(List.of("111111111111111111/ModpackBridge"), ready);
	}

	@Test
	void messagesAreParsedFromRecordedPayloads() throws Exception {
		FakeSocket s = connector.last();
		feed(s, "hello", "ready", "message_create", "message_reply_with_image");
		assertEquals(2, received.size());
		DiscordMessage plain = received.get(0);
		assertEquals("444444444444444444", plain.id());
		assertEquals("555555555555555555", plain.channelId());
		assertEquals("666666666666666666", plain.authorId());
		assertEquals("Вася", plain.label(), "ник на сервере важнее имени");
		assertEquals("привет всем из дискорда!", plain.content());
		assertFalse(plain.fromBot());
		assertNull(plain.reference());
		assertTrue(plain.attachments().isEmpty());

		DiscordMessage reply = received.get(1);
		assertEquals("Petya", reply.label(), "без ника — глобальное имя");
		assertTrue(reply.mentions("111111111111111111"));
		assertEquals("777777777777777777", reply.reference().messageId());
		assertEquals("111111111111111111", reply.reference().authorId());
		assertTrue(reply.reference().content().contains("Iron Ingot"));
		assertEquals(1, reply.images().size());
		assertEquals("image/png", reply.images().get(0).contentType());
		assertTrue(reply.images().get(0).url().startsWith("https://cdn.discordapp.com/"));
		assertEquals(8, gateway.seq());
	}

	@Test
	void heartbeatCarriesSequenceAndMissingAckReconnectsWithResume() throws Exception {
		FakeSocket s = connector.last();
		feed(s, "hello", "ready", "message_create");
		gateway.heartbeatTick(s);
		assertEquals(1, s.lastOp());
		assertEquals(7, s.sent.get(s.sent.size() - 1).get("d").getAsInt());
		feed(s, "heartbeat_ack");
		gateway.heartbeatTick(s); // подтверждён — шлём следующий
		assertEquals(1, s.lastOp());
		gateway.heartbeatTick(s); // не подтверждён — считаем соединение мёртвым
		assertEquals(4000, s.closedWith, "закрываем не кодом 1000, чтобы сессию можно было возобновить");
		connector.awaitNext(gateway);
		FakeSocket next = connector.last();
		assertEquals("wss://gateway-us-east1-c.discord.gg?v=10&encoding=json", connector.urls.get(1), "resume — по resume_gateway_url");
		feed(next, "hello");
		JsonObject resume = next.sent.get(0);
		assertEquals(6, resume.get("op").getAsInt());
		assertEquals("a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6", resume.getAsJsonObject("d").get("session_id").getAsString());
		assertEquals(7, resume.getAsJsonObject("d").get("seq").getAsInt());
		assertEquals(TOKEN, resume.getAsJsonObject("d").get("token").getAsString());
	}

	@Test
	void reconnectOpResumesAndInvalidSessionIdentifiesAgain() throws Exception {
		FakeSocket s = connector.last();
		feed(s, "hello", "ready", "reconnect");
		assertEquals(4000, s.closedWith);
		connector.awaitNext(gateway);
		FakeSocket second = connector.last();
		feed(second, "hello");
		assertEquals(6, second.lastOp(), "op 7 → resume");

		feed(second, "invalid_session");
		connector.awaitNext(gateway);
		FakeSocket third = connector.last();
		assertEquals("wss://gateway.discord.gg?v=10&encoding=json", connector.urls.get(2), "новая сессия — по основному адресу");
		feed(third, "hello");
		assertEquals(2, third.lastOp(), "op 9 с d=false → identify");
		assertNull(gateway.sessionId());
	}

	@Test
	void closeCodesDecideBetweenResumeIdentifyAndStop() throws Exception {
		FakeSocket s = connector.last();
		feed(s, "hello", "ready");
		gateway.onClose(s, 1006, "abnormal");
		connector.awaitNext(gateway);
		assertTrue(gateway.resumePending());
		FakeSocket second = connector.last();
		feed(second, "hello", "ready");
		gateway.onClose(second, 4009, "session timed out");
		connector.awaitNext(gateway);
		assertFalse(gateway.resumePending());
		FakeSocket third = connector.last();
		gateway.onClose(third, 4014, "disallowed intents");
		assertTrue(gateway.isFatal());
		assertTrue(DiscordGateway.hint(4014).contains("Message Content Intent"));
		Thread.sleep(50);
		assertEquals(3, connector.sockets.size(), "после фатального кода не переподключаемся");
	}

	@Test
	void ignoresFramesFromStaleSocketAndGarbage() throws Exception {
		FakeSocket s = connector.last();
		feed(s, "hello", "ready", "reconnect");
		connector.awaitNext(gateway);
		gateway.onText(s, fixture("message_create")); // хвост старого соединения
		assertTrue(received.isEmpty());
		gateway.onClose(s, 1006, "late close of the old socket");
		Thread.sleep(30);
		assertEquals(2, connector.sockets.size(), "запоздалое закрытие старого сокета не плодит переподключений");
		gateway.onText(connector.last(), "not json at all");
		gateway.onText(connector.last(), "{\"op\": 0, \"t\": \"GUILD_CREATE\", \"d\": {\"id\": \"1\"}, \"s\": 3}");
		assertEquals(3, gateway.seq());
	}

	@Test
	void tokenNeverLeaksIntoDescriptions() {
		String text = "Discord 401: bad " + TOKEN + " in Authorization";
		assertFalse(DiscordApi.redact(text).contains(TOKEN));
		assertTrue(DiscordApi.redact(text).contains("<token>"));
		assertEquals("ok 1.2.3", DiscordApi.redact("ok 1.2.3"));
	}
}
