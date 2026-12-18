package dev.modpack.bridge.game;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.modpack.bridge.llm.DailyLimit;
import dev.modpack.bridge.llm.LlmAnswer;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class GameQuestionsTest {
	static final class FakeAsker implements GameQuestions.Asker {
		final List<String[]> calls = new ArrayList<>();

		@Override
		public LlmAnswer ask(String question, String systemPrompt, String sessionId) {
			calls.add(new String[] {question, sessionId});
			return new LlmAnswer("ответ " + calls.size(), "s" + calls.size(), true, 1, List.of(), LlmAnswer.Usage.ZERO, 0);
		}
	}

	private static GameQuestions.Request request(String id, String player, String key, String question, String continueId) {
		return new GameQuestions.Request(id, player, key, question, null, continueId);
	}

	@Test
	void promptContainsContext() {
		JsonObject context = JsonParser.parseString("{\"main_hand\": {\"id\": \"minecraft:diamond\"}}").getAsJsonObject();
		String prompt = GameQuestions.buildPrompt("Vasya", "что это?", context, "");
		assertTrue(prompt.contains("Vasya") && prompt.contains("minecraft:diamond"), prompt);
		assertTrue(GameQuestions.buildPrompt("Steve", "хватит?", null, "Инвентарь Steve: 3× Iron Ingot")
				.contains("Инвентарь Steve: 3× Iron Ingot"));
	}

	@Test
	void answerSentMirroredAndSessionContinues() {
		List<String> sent = new ArrayList<>();
		List<String[]> mirrored = new ArrayList<>();
		FakeAsker asker = new FakeAsker();
		GameQuestions game = new GameQuestions(asker, () -> "sys", new DailyLimit(5),
				(player, q, answer, session) -> mirrored.add(new String[] {player, q, answer, session}));
		game.handle(request("q1", "Vasya", "u1", "привет", null), "", sent::add);
		game.handle(request("q2", "Vasya", "u1", "а ещё?", null), "", sent::add);
		assertEquals(List.of("ответ 1", "ответ 2"), sent);
		assertEquals(List.of("Vasya", "привет", "ответ 1", "s1"), List.of(mirrored.get(0)));
		assertEquals("s1", asker.calls.get(1)[1]);
	}

	@Test
	void dailyLimit() {
		List<String> sent = new ArrayList<>();
		GameQuestions game = new GameQuestions(new FakeAsker(), () -> "sys", new DailyLimit(1), null);
		game.handle(request("a", "P", "u", "1", null), "", sent::add);
		game.handle(request("b", "P", "u", "2", null), "", sent::add);
		assertTrue(sent.get(1).contains("лимит"), sent.get(1));
		game.handle(request("c", "Q", "v", "  ", null), "", sent::add);
		assertEquals("Напиши вопрос после /ai.", sent.get(2));
	}

	@Test
	void continueSpecificAnswerByAnotherPlayer() {
		List<String> sent = new ArrayList<>();
		FakeAsker asker = new FakeAsker();
		GameQuestions game = new GameQuestions(asker, () -> "sys", new DailyLimit(10), null);
		game.handle(request("a1", "Vasya", "u1", "первый", null), "", sent::add);
		game.handle(request("b1", "Petya", "u2", "уточню", "a1"), "", sent::add);
		assertEquals("s1", asker.calls.get(1)[1]); // Петя продолжил разговор Васи
		game.handle(request("c1", "Petya", "u2", "?", "zzz"), "", sent::add);
		assertTrue(sent.get(sent.size() - 1).contains("не помню"));
		assertNull(asker.calls.get(0)[1]);
	}

	@Test
	void clipForGame() {
		String shortText = "коротко";
		assertEquals(shortText, GameQuestions.clipForGame(shortText, true, GameQuestions.GAME_MAX_CHARS));
		StringBuilder longText = new StringBuilder();
		for (int i = 0; i < 20; i++) {
			longText.append("Абзац ").append(i).append(": ").append("слово ".repeat(30)).append("\n\n");
		}
		String clipped = GameQuestions.clipForGame(longText.toString().strip(), true, 500);
		assertTrue(clipped.length() < 560, String.valueOf(clipped.length()));
		assertTrue(clipped.endsWith("…(полный ответ — у бота в Telegram/Discord)"), clipped);
		assertTrue(clipped.contains("Абзац 0"));
		assertTrue(GameQuestions.clipForGame(longText.toString(), false, 500).endsWith("…(спроси подробнее отдельным вопросом)"));
	}

	@Test
	void inventoryAttachedToQuestion() {
		FakeAsker asker = new FakeAsker();
		GameQuestions game = new GameQuestions(asker, () -> "sys", new DailyLimit(5), null);
		game.handle(request("q", "Steve", "u", "хватит на кирку?", null), "Инвентарь Steve: 3× Iron Ingot", t -> {
		});
		assertTrue(asker.calls.get(0)[0].contains("Инвентарь Steve: 3× Iron Ingot"));
	}
}
