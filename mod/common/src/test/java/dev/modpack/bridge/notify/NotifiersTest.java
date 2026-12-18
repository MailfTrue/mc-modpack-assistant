package dev.modpack.bridge.notify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.modpack.bridge.BridgeConfig;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class NotifiersTest {
	static class Recording implements Notifier {
		final List<String> log = new ArrayList<>();

		@Override
		public String name() {
			return "Rec";
		}

		@Override
		public void start() {
			log.add("start");
		}

		@Override
		public void stop() {
			log.add("stop");
		}

		@Override
		public void onEvent(ServerEvent event, boolean announce) {
			log.add(event.kind() + (announce ? "+" : "-"));
		}

		@Override
		public void mirrorGameQuestion(String player, String question, String answer, String sessionId) {
			log.add("mirror:" + player);
		}
	}

	@Test
	void flagsFilterAnnouncementsButEveryEventReachesEveryNotifier() {
		BridgeConfig.Events flags = new BridgeConfig.Events();
		flags.chat = false;
		flags.death = false;
		Recording a = new Recording();
		Recording b = new Recording();
		Notifier broken = new Recording() {
			@Override
			public void onEvent(ServerEvent event, boolean announce) {
				throw new IllegalStateException("boom");
			}
		};
		Notifiers all = new Notifiers(List.of(a, broken, b), flags);
		all.start();
		all.publish(ServerEvent.of("server_started"));
		all.publish(ServerEvent.chat("V", "hi"));
		all.publish(ServerEvent.death("V", "died"));
		all.publish(ServerEvent.player("join", "V"));
		all.publish(ServerEvent.of("unknown"));
		all.mirrorGameQuestion("V", "q", "a", "s");
		all.stop();
		List<String> expected = List.of("start", "server_started+", "chat-", "death-", "join+", "unknown-", "mirror:V", "stop");
		assertEquals(expected, a.log);
		assertEquals(expected, b.log, "ошибка одного канала не мешает другим");
		assertEquals("Rec, Rec, Rec", all.describe());
		assertEquals("выключены", new Notifiers(List.of(), flags).describe());
		assertTrue(new Notifiers(List.of(), flags).isEmpty());
	}

	@Test
	void eventTextIsMarkupAgnostic() {
		Markup plain = new Markup() {
			@Override
			public String escape(String text) {
				return text;
			}

			@Override
			public String bold(String escaped) {
				return "[" + escaped + "]";
			}

			@Override
			public String italic(String escaped) {
				return "/" + escaped + "/";
			}

			@Override
			public String code(String escaped) {
				return "'" + escaped + "'";
			}
		};
		assertEquals("➖ [Vasya] вышел с сервера", EventText.format(ServerEvent.player("leave", "Vasya"), plain));
		assertEquals("🌐 Адрес: 'mc'", StatusBoard.render(StatusBoard.ServerState.starting(), "", "mc", plain).split("\n")[1]);
		assertTrue(ServerEvent.chat("a", "b").isChat());
		assertEquals("Iron Ingot", TextSplit.itemName("ingots/iron_ingot"));
	}
}
