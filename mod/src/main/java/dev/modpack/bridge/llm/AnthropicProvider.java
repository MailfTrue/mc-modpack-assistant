package dev.modpack.bridge.llm;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.core.RequestOptions;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.models.beta.AnthropicBeta;
import com.anthropic.models.beta.messages.BetaBase64ImageSource;
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral;
import com.anthropic.models.beta.messages.BetaContentBlock;
import com.anthropic.models.beta.messages.BetaContentBlockParam;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaMessageParam;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.BetaTextBlockParam;
import com.anthropic.models.beta.messages.BetaThinkingConfigAdaptive;
import com.anthropic.models.beta.messages.BetaTool;
import com.anthropic.models.beta.messages.BetaToolResultBlockParam;
import com.anthropic.models.beta.messages.BetaToolUseBlock;
import com.anthropic.models.beta.messages.BetaUsage;
import com.anthropic.models.beta.messages.BetaWebFetchTool20260318;
import com.anthropic.models.beta.messages.BetaWebSearchTool20260318;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Claude через Anthropic Java SDK (beta Messages API): ручной цикл tool use, адаптивное мышление, effort,
 * серверные web_search/web_fetch, кэширование системного промпта и описаний инструментов,
 * серверные fallbacks при отказе классификаторов (для моделей, где они поддерживаются).
 */
public final class AnthropicProvider implements LlmProvider {
	private static final Logger LOG = LoggerFactory.getLogger("modpack-bridge/llm");
	private static final Gson GSON = new Gson();
	private static final int SESSION_CAPACITY = 2000;
	private static final long SESSION_TTL_MS = 6 * 60 * 60 * 1000L;
	private static final int WEB_SEARCH_MAX_USES = 5;
	private static final int WEB_FETCH_MAX_USES = 5;

	public record Settings(
			String apiKey,
			String baseUrl,
			String model,
			String effort,
			int maxTurns,
			long maxTokens,
			boolean webSearch,
			boolean fallbacks) {
	}

	private final AnthropicClient client;
	private final Settings settings;
	private final String model;
	private final SessionStore<List<BetaMessageParam>> sessions = new SessionStore<>(SESSION_CAPACITY, SESSION_TTL_MS);

	public AnthropicProvider(Settings settings) {
		this.settings = settings;
		this.model = resolveModel(settings.model());
		AnthropicOkHttpClient.Builder builder = AnthropicOkHttpClient.builder()
				.apiKey(settings.apiKey())
				.maxRetries(2)
				.timeout(Duration.ofMinutes(10));
		if (settings.baseUrl() != null && !settings.baseUrl().isBlank()) {
			builder.baseUrl(settings.baseUrl());
		}
		this.client = builder.build();
	}

	/** Короткие имена из конфига: opus → claude-opus-5-5, sonnet → claude-sonnet-5-5, haiku → claude-haiku-5-5. */
	public static String resolveModel(String configured) {
		String m = configured == null ? "" : configured.strip().toLowerCase(Locale.ROOT);
		return switch (m) {
			case "", "opus" -> "claude-opus-5-5";
			case "sonnet" -> "claude-sonnet-5-5";
			case "haiku" -> "claude-haiku-5-5";
			default -> configured.strip();
		};
	}

	/** Серверные fallbacks есть у Opus 5.5 / Opus 5 / Sonnet 5.5 / Fable; у Haiku и старых моделей запрос с ними упадёт. */
	static boolean supportsFallbacks(String model) {
		return model.contains("opus-5") || model.contains("sonnet-5-5") || model.contains("fable") || model.contains("mythos");
	}

	@Override
	public String model() {
		return model;
	}

	@Override
	public LlmAnswer ask(LlmRequest request) throws Exception {
		long deadline = System.currentTimeMillis() + request.timeout().toMillis();
		String sessionId = request.sessionId();
		List<BetaMessageParam> history = sessions.get(sessionId);
		if (history == null) {
			sessionId = SessionStore.newId();
			history = new ArrayList<>();
		} else {
			history = new ArrayList<>(history);
		}
		history.add(userMessage(request));

		Map<String, LlmTool> toolsByName = new java.util.HashMap<>();
		for (LlmTool tool : request.tools()) {
			toolsByName.put(tool.name(), tool);
		}
		List<String> toolsUsed = new ArrayList<>();
		LlmAnswer.Usage usage = LlmAnswer.Usage.ZERO;
		int turns = 0;
		String lastText = "";

		while (turns < settings.maxTurns()) {
			long remaining = deadline - System.currentTimeMillis();
			if (remaining <= 0) {
				throw new java.util.concurrent.TimeoutException("deadline");
			}
			turns++;
			MessageCreateParams params = buildParams(request, history);
			RequestOptions options = RequestOptions.builder().timeout(Duration.ofMillis(remaining)).build();
			BetaMessage message = client.beta().messages().create(params, options);
			usage = usage.plus(usage(message.usage()));
			history.add(message.toParam());

			String text = textOf(message);
			if (!text.isBlank()) {
				lastText = text;
			}
			BetaStopReason stop = message.stopReason().orElse(BetaStopReason.END_TURN);
			if (BetaStopReason.TOOL_USE.equals(stop)) {
				List<BetaContentBlockParam> results = new ArrayList<>();
				for (BetaContentBlock block : message.content()) {
					Optional<BetaToolUseBlock> use = block.toolUse();
					if (use.isEmpty()) {
						continue;
					}
					BetaToolUseBlock call = use.get();
					toolsUsed.add(call.name());
					results.add(runTool(toolsByName, call, deadline));
				}
				if (results.isEmpty()) {
					// stop_reason=tool_use без клиентских вызовов — только серверные инструменты; продолжаем.
					history.add(BetaMessageParam.ofUser("Продолжай."));
				} else {
					history.add(BetaMessageParam.ofUserOfContentBlockParams(results));
				}
				continue;
			}
			if (BetaStopReason.PAUSE_TURN.equals(stop)) {
				continue;
			}
			sessions.put(sessionId, history);
			double cost = ModelPricing.estimate(model, usage);
			if (BetaStopReason.REFUSAL.equals(stop)) {
				String why = message.stopDetails().map(d -> d.explanation().orElse("")).orElse("");
				LOG.info("LLM: refusal ({}), ходов {}, ${}", why, turns, String.format(Locale.ROOT, "%.4f", cost));
				String answer = lastText.isBlank()
						? "ИИ отказался отвечать на этот вопрос." + (why.isBlank() ? "" : " " + why)
						: lastText;
				return new LlmAnswer(answer, sessionId, false, turns, toolsUsed, usage, cost);
			}
			if (BetaStopReason.MAX_TOKENS.equals(stop) && lastText.isBlank()) {
				return new LlmAnswer("Ответ не уместился в лимит токенов, попробуй спросить уже.",
						sessionId, false, turns, toolsUsed, usage, cost);
			}
			if (lastText.isBlank()) {
				return new LlmAnswer("ИИ не вернул ответ.", sessionId, false, turns, toolsUsed, usage, cost);
			}
			return new LlmAnswer(lastText, sessionId, true, turns, toolsUsed, usage, cost);
		}
		sessions.put(sessionId, history);
		double cost = ModelPricing.estimate(model, usage);
		return new LlmAnswer("Слишком долго искал и не уложился в лимит шагов. Попробуй уточнить вопрос.",
				sessionId, false, turns, toolsUsed, usage, cost);
	}

	private MessageCreateParams buildParams(LlmRequest request, List<BetaMessageParam> history) {
		BetaCacheControlEphemeral cache = BetaCacheControlEphemeral.builder().build();
		MessageCreateParams.Builder builder = MessageCreateParams.builder()
				.model(model)
				.maxTokens(settings.maxTokens())
				.thinking(BetaThinkingConfigAdaptive.builder().build())
				.outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.of(effort())).build())
				.systemOfBetaTextBlockParams(List.of(
						BetaTextBlockParam.builder().text(request.systemPrompt()).cacheControl(cache).build()))
				.messages(history);
		// Порядок инструментов стабилен (как в списке), поэтому префикс tools+system кэшируется между запросами.
		List<LlmTool> tools = request.tools();
		for (int i = 0; i < tools.size(); i++) {
			LlmTool tool = tools.get(i);
			BetaTool.Builder tb = BetaTool.builder()
					.name(tool.name())
					.description(tool.description())
					.inputSchema(schema(tool.inputSchema()));
			if (i == tools.size() - 1 && !settings.webSearch()) {
				tb.cacheControl(cache);
			}
			builder.addTool(tb.build());
		}
		if (settings.webSearch()) {
			builder.addTool(BetaWebSearchTool20260318.builder().maxUses((long) WEB_SEARCH_MAX_USES).build());
			builder.addTool(BetaWebFetchTool20260318.builder().maxUses((long) WEB_FETCH_MAX_USES)
					.cacheControl(cache).build());
		}
		if (settings.fallbacks() && supportsFallbacks(model)) {
			builder.fallbacksDefault().addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01);
		}
		return builder.build();
	}

	private String effort() {
		String e = settings.effort() == null ? "" : settings.effort().strip().toLowerCase(Locale.ROOT);
		return switch (e) {
			case "low", "medium", "high", "xhigh", "max" -> e;
			default -> "medium";
		};
	}

	private static BetaTool.InputSchema schema(JsonObject json) {
		BetaTool.InputSchema.Builder builder = BetaTool.InputSchema.builder().type(JsonValue.from("object"));
		JsonObject props = json.has("properties") ? json.getAsJsonObject("properties") : new JsonObject();
		BetaTool.InputSchema.Properties.Builder pb = BetaTool.InputSchema.Properties.builder();
		for (Map.Entry<String, JsonElement> entry : props.entrySet()) {
			pb.putAdditionalProperty(entry.getKey(), JsonValue.from(toPlain(entry.getValue())));
		}
		builder.properties(pb.build());
		if (json.has("required")) {
			List<String> required = new ArrayList<>();
			json.getAsJsonArray("required").forEach(e -> required.add(e.getAsString()));
			builder.required(required);
		}
		return builder.build();
	}

	/** Gson-дерево → обычные Map/List/String/Number, которые понимает JsonValue.from. */
	private static Object toPlain(JsonElement element) {
		if (element == null || element.isJsonNull()) {
			return null;
		}
		if (element.isJsonPrimitive()) {
			var p = element.getAsJsonPrimitive();
			if (p.isBoolean()) {
				return p.getAsBoolean();
			}
			if (p.isNumber()) {
				Number n = p.getAsNumber();
				double d = n.doubleValue();
				return d == Math.rint(d) && Math.abs(d) < 1e15 ? (Object) (long) d : (Object) d;
			}
			return p.getAsString();
		}
		if (element.isJsonArray()) {
			List<Object> list = new ArrayList<>();
			element.getAsJsonArray().forEach(e -> list.add(toPlain(e)));
			return list;
		}
		Map<String, Object> map = new java.util.LinkedHashMap<>();
		for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) {
			map.put(entry.getKey(), toPlain(entry.getValue()));
		}
		return map;
	}

	private static BetaMessageParam userMessage(LlmRequest request) {
		if (request.images().isEmpty()) {
			return BetaMessageParam.ofUser(request.text());
		}
		List<BetaContentBlockParam> blocks = new ArrayList<>();
		for (LlmImage image : request.images()) {
			blocks.add(BetaContentBlockParam.ofImage(BetaBase64ImageSource.builder()
					.data(Base64.getEncoder().encodeToString(image.data()))
					.mediaType(BetaBase64ImageSource.MediaType.of(image.mediaType()))
					.build()));
		}
		blocks.add(BetaContentBlockParam.ofText(request.text()));
		return BetaMessageParam.ofUserOfContentBlockParams(blocks);
	}

	private BetaContentBlockParam runTool(Map<String, LlmTool> tools, BetaToolUseBlock call, long deadline) {
		LlmTool tool = tools.get(call.name());
		BetaToolResultBlockParam.Builder result = BetaToolResultBlockParam.builder().toolUseId(call.id());
		if (tool == null) {
			LOG.info("LLM: отказано {}: инструмент недоступен", call.name());
			return BetaContentBlockParam.ofToolResult(
					result.content("инструмент " + call.name() + " недоступен").isError(true).build());
		}
		JsonObject input;
		try {
			input = JsonParser.parseString(call._input().toString()).getAsJsonObject();
		} catch (RuntimeException e) {
			input = new JsonObject();
		}
		long started = System.currentTimeMillis();
		try {
			String text = tool.call(input);
			if (text == null || text.isBlank()) {
				text = "(пусто)";
			}
			LOG.debug("LLM: {} {} -> {} симв., {} мс", call.name(), GSON.toJson(input), text.length(),
					System.currentTimeMillis() - started);
			return BetaContentBlockParam.ofToolResult(result.content(text).build());
		} catch (Exception e) {
			LOG.warn("LLM: ошибка инструмента {} {}: {}", call.name(), GSON.toJson(input), e.toString());
			return BetaContentBlockParam.ofToolResult(
					result.content("ошибка инструмента: " + e.getMessage()).isError(true).build());
		}
	}

	private static String textOf(BetaMessage message) {
		StringBuilder sb = new StringBuilder();
		for (BetaContentBlock block : message.content()) {
			block.text().ifPresent(t -> {
				if (sb.length() > 0) {
					sb.append('\n');
				}
				sb.append(t.text());
			});
		}
		return sb.toString().strip();
	}

	private static LlmAnswer.Usage usage(BetaUsage u) {
		long searches = u.serverToolUse().map(s -> s.webSearchRequests() + s.webFetchRequests()).orElse(0L);
		return new LlmAnswer.Usage(
				u.inputTokens(),
				u.cacheCreationInputTokens().orElse(0L),
				u.cacheReadInputTokens().orElse(0L),
				u.outputTokens(),
				searches);
	}

	/** Понятное для логов описание ошибки API без тела запроса (в теле нет секретов, но и нечего там читать). */
	public static String describe(Throwable e) {
		if (e instanceof AnthropicServiceException se) {
			return "HTTP " + se.statusCode() + " " + e.getClass().getSimpleName() + ": " + firstLine(se.getMessage());
		}
		return e.getClass().getSimpleName() + ": " + firstLine(e.getMessage());
	}

	private static String firstLine(String s) {
		if (s == null) {
			return "";
		}
		int nl = s.indexOf('\n');
		String line = nl >= 0 ? s.substring(0, nl) : s;
		return line.length() > 300 ? line.substring(0, 300) + "…" : line;
	}

	@Override
	public void close() {
		client.close();
	}
}
