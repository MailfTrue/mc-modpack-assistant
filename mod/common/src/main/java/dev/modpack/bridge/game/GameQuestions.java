package dev.modpack.bridge.game;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import dev.modpack.bridge.llm.DailyLimit;
import dev.modpack.bridge.llm.LlmAnswer;
import dev.modpack.bridge.llm.SessionStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Вопросы /ai из игры: контекст игрока → LLM → короткий ответ в игровой чат (+ копия в Telegram и Discord).
 * Чистая логика без Minecraft: вызывается в рабочем потоке, ответ отдаёт через callback.
 */
public final class GameQuestions {
	private static final Logger LOG = LoggerFactory.getLogger("modpack-bridge/game");
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
	/** Повторный /ai в течение этого времени продолжает разговор игрока. */
	public static final long SESSION_TTL_MS = 15 * 60 * 1000L;
	/** Сколько ответов помнить для кнопки «уточнить» (/ai re <id>) и reply из мессенджера. */
	public static final int MAX_ANSWERS = 2000;
	/** Длинные ответы мод показывает книгой (до ~100 страниц); сверх этого обрезаем — полный текст у бота в мессенджере. */
	public static final int GAME_MAX_CHARS = 12000;

	/** Блокирующий вопрос к модели (Assistant или заглушка в тестах). */
	public interface Asker {
		LlmAnswer ask(String question, String systemPrompt, String sessionId);
	}

	/** Копия в мессенджеры (Telegram, Discord): (игрок, вопрос, ответ, id сессии LLM); reply на неё продолжит этот разговор. */
	public interface Mirror {
		void mirror(String player, String question, String answer, String sessionId);
	}

	/**
	 * @param id         короткий id вопроса (он же id ответа для книги и /ai re)
	 * @param player     ник
	 * @param key        ключ игрока для сессий и лимита (uuid или ник)
	 * @param question   текст
	 * @param context    контекст из игры (руки, блок, позиция) или null
	 * @param continueId продолжить разговор по id ответа или null
	 */
	public record Request(String id, String player, String key, String question, JsonObject context, String continueId) {
	}

	private final Asker asker;
	private final Supplier<String> systemPrompt;
	private final DailyLimit limit;
	private final Mirror mirror;
	private final SessionStore<String> sessions = new SessionStore<>(10_000, SESSION_TTL_MS);
	/** id вопроса → сессия LLM. */
	private final SessionStore<String> answers = new SessionStore<>(MAX_ANSWERS, 365L * 24 * 60 * 60 * 1000);

	public GameQuestions(Asker asker, Supplier<String> systemPrompt, DailyLimit limit, Mirror mirror) {
		this.asker = asker;
		this.systemPrompt = systemPrompt;
		this.limit = limit;
		this.mirror = mirror;
	}

	/** Длинный ответ залил бы весь игровой чат: обрезаем по границе абзаца/строки, полный — у бота в мессенджере. */
	public static String clipForGame(String text, boolean mirrored, int limit) {
		if (text.length() <= limit) {
			return text;
		}
		String cut = text.substring(0, limit);
		for (String separator : new String[] {"\n\n", "\n", ". "}) {
			int position = cut.lastIndexOf(separator);
			if (position > limit / 2) {
				cut = cut.substring(0, position);
				break;
			}
		}
		String tail = mirrored ? "полный ответ — у бота в Telegram/Discord" : "спроси подробнее отдельным вопросом";
		return cut.stripTrailing() + "\n…(" + tail + ")";
	}

	public static String buildPrompt(String player, String question, JsonObject context, String inventory) {
		StringBuilder prompt = new StringBuilder("Вопрос от игрока ").append(player).append(" (в игре):\n").append(question);
		if (context != null && context.size() > 0) {
			prompt.append("\n\nКонтекст игрока (данные из игры):\n").append(GSON.toJson(context));
		}
		if (inventory != null && !inventory.isEmpty()) {
			prompt.append("\n\nИнвентарь игрока прямо сейчас (уже получен, повторно запрашивать не нужно):\n").append(inventory);
		}
		return prompt.toString();
	}

	/**
	 * Обработать вопрос (блокирующе, в рабочем потоке). reply получает текст для игрового чата.
	 *
	 * @param inventory уже отформатированный инвентарь игрока или пусто
	 */
	public void handle(Request request, String inventory, Consumer<String> reply) {
		String question = request.question() == null ? "" : request.question().strip();
		if (question.isEmpty()) {
			reply.accept("Напиши вопрос после /ai.");
			return;
		}
		if (!limit.tryAcquire(request.key())) {
			reply.accept("На сегодня лимит вопросов (" + limit.perDay() + ") исчерпан.");
			return;
		}
		String sessionId = null;
		if (request.continueId() != null && !request.continueId().isEmpty()) {
			sessionId = answers.get(request.continueId());
			if (sessionId == null) {
				reply.accept("Этот разговор я уже не помню — спроси заново через /ai.");
				return;
			}
		} else {
			sessionId = sessions.get(request.key());
		}
		LOG.info("игра: вопрос от {}: {}", request.player(), question.length() > 200 ? question.substring(0, 200) : question);
		LlmAnswer answer = asker.ask(buildPrompt(request.player(), question, request.context(), inventory),
				systemPrompt.get(), sessionId);
		if (answer.sessionId() != null) {
			sessions.put(request.key(), answer.sessionId());
			if (request.id() != null) {
				answers.put(request.id(), answer.sessionId());
			}
		}
		reply.accept(clipForGame(answer.text(), mirror != null, GAME_MAX_CHARS));
		if (mirror != null) {
			mirror.mirror(request.player(), question, answer.text(), answer.sessionId());
		}
	}
}
