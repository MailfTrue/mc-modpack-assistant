package dev.modpack.bridge;

import com.google.gson.JsonObject;
import dev.modpack.bridge.game.GameQuestions;
import dev.modpack.bridge.knowledge.KnowledgeIndex;
import dev.modpack.bridge.knowledge.KnowledgeTools;
import dev.modpack.bridge.knowledge.LiveServer;
import dev.modpack.bridge.llm.AnthropicProvider;
import dev.modpack.bridge.llm.Assistant;
import dev.modpack.bridge.llm.DailyLimit;
import dev.modpack.bridge.llm.FileAccess;
import dev.modpack.bridge.llm.FileTools;
import dev.modpack.bridge.llm.LlmProvider;
import dev.modpack.bridge.llm.LlmTool;
import dev.modpack.bridge.llm.PackInfo;
import dev.modpack.bridge.llm.Prompts;
import dev.modpack.bridge.telegram.Events;
import dev.modpack.bridge.telegram.StatusBoard;
import dev.modpack.bridge.telegram.TelegramApi;
import dev.modpack.bridge.telegram.TelegramBot;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.DisplayInfo;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.GameRules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Серверный мод: ИИ-помощник (/ai в игре, Claude API напрямую), Telegram-бот (вопросы, события сервера,
 * мост чата) и индекс знаний о сборке — всё в одном jar, без внешних сервисов. Клиентам ставить не нужно.
 *
 * <p>Общее ядро для Fabric и Forge: модули загрузчиков (FabricBridge, ForgeBridge) вызывают {@link #init} на выделенном
 * сервере, а потом передают сюда события сервера через методы on*.
 */
public final class ModpackBridge {
	public static final String MOD_ID = "modpack_bridge";
	private static final Logger LOG = LoggerFactory.getLogger(MOD_ID);

	private static BridgeConfig config;
	private static GameAi gameAi;
	private static Assistant assistant;
	private static KnowledgeIndex knowledge;
	private static TelegramBot telegram;
	private static StatusBoard status;
	private static volatile Prompts prompts;
	private static volatile MinecraftServer server;
	private static Path serverDir;
	private static Platform platform;

	private ModpackBridge() {
	}

	/** API загрузчика; null до {@link #init}. */
	public static Platform platform() {
		return platform;
	}

	/** Запуск на выделенном сервере. false — мост выключен (не прочитался конфиг): события можно не подключать. */
	public static boolean init(Platform loader) {
		platform = loader;
		Path path = loader.configDir().resolve("modpack-bridge.json");
		try {
			config = BridgeConfig.loadOrCreate(path);
		} catch (Exception e) {
			LOG.error("bridge disabled: cannot read {}: {}", path, e.getMessage());
			config = null;
			return false;
		}
		String version = loader.modVersion(MOD_ID);
		serverDir = loader.gameDir().toAbsolutePath().normalize();
		knowledge = new KnowledgeIndex(serverDir);
		prompts = new Prompts(PackInfo.detect(serverDir, config.llm.packName, config.llm.packNotes));
		LiveServer live = new ServerLive();

		assistant = buildAssistant(live);
		if (!config.telegram.token.isBlank()) {
			TelegramApi api = new TelegramApi(config.telegram.token.strip());
			TelegramBot.Settings settings = new TelegramBot.Settings(new HashSet<>(config.telegram.allowedChatIds),
					config.telegram.eventsChat(), config.llm.questionsPerUserPerDay, config.llm.packName);
			telegram = new TelegramBot(api, assistant, () -> prompts.telegram(), settings, live, (from, text) -> {
				MinecraftServer s = server;
				if (s != null && !text.isBlank()) {
					s.execute(() -> s.getPlayerList().broadcastSystemMessage(GameText.telegram(from, text), false));
				}
			});
			if (settings.eventsChatId() != null && config.telegram.status.pinned) {
				status = new StatusBoard(api, settings.eventsChatId(), serverDir, config.llm.packName,
						config.telegram.status.address, config.telegram.status.panelUrl, live);
			}
		} else {
			LOG.info("telegram: токен не задан — бот выключен");
		}

		GameQuestions questions = assistant == null ? null : new GameQuestions(
				(q, system, session) -> assistant.ask(q, system, List.of(), session),
				() -> prompts.game(),
				new DailyLimit(config.llm.questionsPerUserPerDay),
				telegram == null ? null : (player, q, answer, session) -> telegram.mirrorGameQuestion(player, q, answer, session));
		gameAi = new GameAi(questions, assistant == null ? Runnable::run : assistant.executor(), knowledge);
		LOG.info("Modpack Bridge {} ({}) started: ИИ {}, Telegram {}", version, loader.name(),
				assistant == null ? "выключен (нет llm.apiKey)" : assistant.model(),
				telegram == null ? "выключен" : "включён");
		return true;
	}

	/** null — ключа нет: /ai и бот отвечают, что ИИ не настроен. Ключ в логи не попадает. */
	private static Assistant buildAssistant(LiveServer live) {
		String apiKey = config.llm.resolveApiKey();
		if (apiKey == null) {
			LOG.warn("ИИ выключен: задай llm.apiKey в config/modpack-bridge.json или переменную окружения ANTHROPIC_API_KEY");
			return null;
		}
		String providerName = config.llm.provider == null ? "anthropic" : config.llm.provider.strip().toLowerCase();
		LlmProvider provider;
		if (providerName.isEmpty() || providerName.equals("anthropic")) {
			provider = new AnthropicProvider(new AnthropicProvider.Settings(apiKey, config.llm.baseUrl,
					config.llm.model, config.llm.effort, config.llm.maxTurns, Math.max(1024, config.llm.maxTokens),
					config.llm.webSearch, config.llm.fallbacks));
		} else {
			LOG.error("ИИ выключен: неизвестный llm.provider '{}' (поддерживается anthropic)", providerName);
			return null;
		}
		List<LlmTool> tools = new ArrayList<>(new KnowledgeTools(knowledge, live).tools());
		tools.addAll(new FileTools(new FileAccess(serverDir)).tools());
		return new Assistant(provider, tools, Duration.ofSeconds(Math.max(30, config.llm.timeoutSeconds)),
				config.llm.maxParallel);
	}

	/** Команды /ai и /ai_book. Загрузчик вызывает при регистрации команд (после {@link #init}). */
	public static void registerCommands(CommandDispatcher<CommandSourceStack> dispatcher) {
		if (gameAi != null) {
			gameAi.register(dispatcher);
		}
	}

	public static void onServerStarting(MinecraftServer s) {
		if (config == null) {
			return;
		}
		server = s;
		gameAi.setServer(s);
		if (telegram != null) {
			telegram.start();
		}
		if (status != null) {
			background("modpack-bridge-status-start", () -> status.start());
		}
	}

	public static void onServerStarted(MinecraftServer s) {
		if (config == null) {
			return;
		}
		if (config.events.server) {
			notify(Events.Event.of("server_started"));
		}
		if (status != null) {
			status.onEvent("server_started");
		}
		if (config.export) {
			exportData(s);
		} else {
			background("modpack-bridge-index", ModpackBridge::rebuildIndex);
		}
	}

	/** После /reload: рецепты и теги могли поменяться — выгрузка заново. */
	public static void onDataPackReload(MinecraftServer s, boolean success) {
		if (config != null && success && config.export) {
			exportData(s);
		}
	}

	public static void onServerStopping(MinecraftServer s) {
		if (config == null) {
			return;
		}
		if (config.events.server) {
			notify(Events.Event.of("server_stopping"));
		}
		if (status != null) {
			status.onEvent("server_stopping");
		}
	}

	public static void onServerStopped(MinecraftServer s) {
		if (config != null) {
			shutdown();
		}
	}

	public static void onPlayerJoin(ServerPlayer player) {
		if (config == null) {
			return;
		}
		if (config.events.joinLeave) {
			notify(Events.Event.player("join", player.getGameProfile().getName()));
		}
		if (status != null) {
			status.onEvent("join");
		}
	}

	public static void onPlayerLeave(ServerPlayer player) {
		if (config == null) {
			return;
		}
		if (config.events.joinLeave) {
			notify(Events.Event.player("leave", player.getGameProfile().getName()));
		}
		if (status != null) {
			status.onEvent("leave");
		}
	}

	public static void onDeath(LivingEntity entity, DamageSource source) {
		if (config != null && config.events.death && entity instanceof ServerPlayer player) {
			notify(Events.Event.death(player.getGameProfile().getName(),
					source.getLocalizedDeathMessage(player).getString()));
		}
	}

	/** Сообщение игрока в общий чат (текст уже без форматирования). */
	public static void onChat(ServerPlayer sender, String text) {
		if (config != null && config.events.chat) {
			notify(Events.Event.chat(sender.getGameProfile().getName(), text));
		}
	}

	/**
	 * Игрок только что завершил достижение. Как ванилла, объявляем только те, что пишутся в чат
	 * (без рецептов и скрытых служебных) и только при включённом announceAdvancements.
	 */
	public static void onAdvancement(ServerPlayer player, Advancement advancement) {
		if (config == null || !config.events.advancement) {
			return;
		}
		DisplayInfo display = advancement.getDisplay();
		if (display == null || !display.shouldAnnounceChat()
				|| !player.level().getGameRules().getBoolean(GameRules.RULE_ANNOUNCE_ADVANCEMENTS)) {
			return;
		}
		notify(Events.Event.advancement(player.getGameProfile().getName(), display.getTitle().getString(),
				display.getDescription().getString(), display.getFrame().getName()));
	}

	/** Конец серверного тика: снятие подсветки по таймеру. */
	public static void onServerTick(MinecraftServer s) {
		Highlighter.tick();
	}

	/** Сущность загружается в мир. true — это остаток подсветки с прошлого запуска: загрузчик должен её убрать. */
	public static boolean isLeftoverEntity(Entity entity) {
		return Highlighter.isLeftover(entity);
	}

	private static void notify(Events.Event event) {
		if (telegram == null) {
			return;
		}
		String text = Events.format(event);
		if (text != null) {
			// События сервера — со звуком; ответы бота — без.
			telegram.notify(text, false);
		}
	}

	/** Выгрузка предметов и рецептов для ИИ в <сервер>/modpack-bridge/export (см. DataExport), затем индекс. */
	private static void exportData(MinecraftServer s) {
		Path dir = serverDir.resolve("modpack-bridge").resolve("export");
		try {
			DataExport.run(s, dir, ModpackBridge::rebuildIndex);
		} catch (Exception | LinkageError e) {
			// Выгрузка — вспомогательная функция: никогда не роняем из-за неё сервер.
			LOG.error("data export failed", e);
		}
	}

	/** В фоновом потоке: индекс из выгрузки (с чтением jar-файлов модов) и промпт с версией игры. */
	private static void rebuildIndex() {
		try {
			knowledge.ensure();
			prompts = new Prompts(PackInfo.detect(serverDir, config.llm.packName, config.llm.packNotes));
		} catch (RuntimeException e) {
			LOG.error("индекс: ошибка пересборки", e);
		}
	}

	private static void background(String name, Runnable task) {
		Thread t = new Thread(() -> {
			try {
				task.run();
			} catch (RuntimeException e) {
				LOG.error("{}: ошибка", name, e);
			}
		}, name);
		t.setDaemon(true);
		t.start();
	}

	private static void shutdown() {
		if (status != null) {
			Thread t = new Thread(() -> status.stop(true), "modpack-bridge-status-stop");
			t.setDaemon(true);
			t.start();
			try {
				t.join(5000);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
		if (telegram != null) {
			telegram.stop();
		}
		if (assistant != null) {
			assistant.close();
		}
		server = null;
	}

	/** Живые данные: выполняет запрос в серверном потоке и ждёт результат (не дольше 10 с). */
	private static final class ServerLive implements LiveServer {
		private static final long TIMEOUT_SECONDS = 10;

		@Override
		public boolean connected() {
			return server != null;
		}

		@Override
		public List<String> online() {
			try {
				return submit(s -> s.getPlayerList().getPlayers().stream().map(p -> p.getGameProfile().getName()).toList());
			} catch (LiveException e) {
				return List.of();
			}
		}

		@Override
		public int maxPlayers() {
			try {
				return submit(s -> s.getPlayerList().getMaxPlayers());
			} catch (LiveException e) {
				return 0;
			}
		}

		@Override
		public JsonObject inventory(String player) throws LiveException {
			return submit(s -> {
				ServerPlayer p = find(s, player);
				try {
					return InventoryExport.of(p);
				} catch (Exception | LinkageError e) {
					throw new Wrapped(new LiveException("не удалось прочитать инвентарь: " + e));
				}
			});
		}

		@Override
		public JsonObject meStorage(String player) throws LiveException {
			if (!platform.isModLoaded("ae2")) {
				throw new LiveException("Applied Energistics 2 не установлен");
			}
			return submit(s -> {
				ServerPlayer p = find(s, player);
				try {
					return Ae2Access.storage(p, gameAi.recentMeBlock(p.getUUID()));
				} catch (Exception | LinkageError e) {
					throw new Wrapped(new LiveException("не удалось прочитать ME-сеть: " + e));
				}
			});
		}

		@Override
		public JsonObject nearbyContainers(String player) throws LiveException {
			return submit(s -> {
				ServerPlayer p = find(s, player);
				try {
					return NearbyContainers.scan(p);
				} catch (Exception | LinkageError e) {
					throw new Wrapped(new LiveException("не удалось осмотреть хранилища: " + e));
				}
			});
		}

		@Override
		public int highlight(String player, List<String> positions) throws LiveException {
			return submit(s -> {
				ServerPlayer p = find(s, player);
				List<BlockPos> blocks = new ArrayList<>();
				for (String position : positions) {
					String[] xyz = position.split(" ");
					blocks.add(new BlockPos(Integer.parseInt(xyz[0]), Integer.parseInt(xyz[1]), Integer.parseInt(xyz[2])));
				}
				return Highlighter.highlight(p.serverLevel(), blocks);
			});
		}

		private static ServerPlayer find(MinecraftServer s, String name) {
			return s.getPlayerList().getPlayers().stream()
					.filter(p -> p.getGameProfile().getName().equalsIgnoreCase(name))
					.findFirst()
					.orElseThrow(() -> new Wrapped(new LiveException("игрок " + name + " не в сети")));
		}

		private static final class Wrapped extends RuntimeException {
			Wrapped(LiveException cause) {
				super(cause);
			}
		}

		private static <T> T submit(Function<MinecraftServer, T> task) throws LiveException {
			MinecraftServer s = server;
			if (s == null) {
				throw new LiveException("сервер не запущен");
			}
			try {
				return s.submit(() -> task.apply(s)).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
			} catch (ExecutionException e) {
				Throwable cause = e.getCause();
				if (cause instanceof Wrapped w) {
					throw (LiveException) w.getCause();
				}
				throw new LiveException("ошибка сервера: " + cause);
			} catch (TimeoutException e) {
				throw new LiveException("сервер не ответил");
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new LiveException("прервано");
			}
		}
	}
}
