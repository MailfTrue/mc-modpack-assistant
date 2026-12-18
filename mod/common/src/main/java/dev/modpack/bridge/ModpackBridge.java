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
import dev.modpack.bridge.discord.DiscordApi;
import dev.modpack.bridge.discord.DiscordBot;
import dev.modpack.bridge.discord.DiscordGateway;
import dev.modpack.bridge.discord.DiscordStatus;
import dev.modpack.bridge.notify.Notifier;
import dev.modpack.bridge.notify.Notifiers;
import dev.modpack.bridge.notify.ServerEvent;
import dev.modpack.bridge.telegram.TelegramApi;
import dev.modpack.bridge.telegram.TelegramBot;
import dev.modpack.bridge.telegram.TelegramStatus;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.DisplayInfo;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.GameRules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Серверный мод: ИИ-помощник (/ai в игре, Claude API напрямую), боты Telegram и Discord (вопросы, события
 * сервера, мост чата) и индекс знаний о сборке — всё в одном jar, без внешних сервисов. Клиентам ставить не нужно.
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
	/** Каналы уведомлений (Telegram, Discord); пустой список — боты выключены. */
	private static Notifiers notifiers;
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
		List<Notifier> bots = new ArrayList<>();
		if (!config.telegram.token.isBlank()) {
			bots.add(buildTelegram(live));
		} else {
			LOG.info("telegram: токен не задан — бот выключен");
		}
		if (config.discord.enabled()) {
			bots.add(buildDiscord(live));
		} else {
			LOG.info("discord: токен не задан — бот выключен");
		}
		notifiers = new Notifiers(bots, config.events);

		GameQuestions questions = assistant == null ? null : new GameQuestions(
				(q, system, session) -> assistant.ask(q, system, List.of(), session),
				() -> prompts.game(),
				new DailyLimit(config.llm.questionsPerUserPerDay),
				notifiers.isEmpty() ? null : notifiers::mirrorGameQuestion);
		gameAi = new GameAi(questions, assistant == null ? Runnable::run : assistant.executor(), knowledge);
		LOG.info("Modpack Bridge {} ({}) started: ИИ {}, боты: {}", version, loader.name(),
				assistant == null ? "выключен (нет llm.apiKey)" : assistant.model(), notifiers.describe());
		return true;
	}

	private static TelegramBot buildTelegram(LiveServer live) {
		TelegramApi api = new TelegramApi(config.telegram.token.strip());
		TelegramBot.Settings settings = new TelegramBot.Settings(new HashSet<>(config.telegram.allowedChatIds),
				config.telegram.eventsChat(), config.llm.questionsPerUserPerDay, config.llm.packName);
		TelegramBot bot = new TelegramBot(api, assistant, () -> prompts.telegram(), settings, live,
				relay(GameText::telegram));
		if (settings.eventsChatId() != null && config.telegram.status.pinned) {
			bot.withStatus(TelegramStatus.board(api, settings.eventsChatId(), serverDir, config.llm.packName,
					config.telegram.status.address, config.telegram.status.panelUrl, live));
		}
		return bot;
	}

	private static DiscordBot buildDiscord(LiveServer live) {
		String token = config.discord.token.strip();
		DiscordApi api = new DiscordApi(token);
		DiscordBot.Channels channels = DiscordBot.Channels.of(config.discord.channels);
		if (channels.isEmpty()) {
			LOG.warn("discord: ни один канал не задан (discord.channels) — бот подключится, но писать ему некуда");
		}
		DiscordBot bot = new DiscordBot(api, token, new DiscordGateway.JdkConnector(), assistant, () -> prompts.discord(),
				new DiscordBot.Settings(channels, config.llm.questionsPerUserPerDay, config.llm.packName), live,
				relay(GameText::discord));
		if (!channels.status().isEmpty()) {
			bot.withStatus(DiscordStatus.board(api, channels.status(), config.discord.status.pinned, serverDir,
					config.llm.packName, config.discord.status.address, config.discord.status.panelUrl, live));
		}
		return bot;
	}

	/** Сообщение из мессенджера → всем игрокам в чат (в серверном потоке). */
	private static BiConsumer<String, String> relay(BiFunction<String, String, Component> format) {
		return (from, text) -> {
			MinecraftServer s = server;
			if (s != null && !text.isBlank()) {
				s.execute(() -> s.getPlayerList().broadcastSystemMessage(format.apply(from, text), false));
			}
		};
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
		notifiers.start();
	}

	public static void onServerStarted(MinecraftServer s) {
		if (config == null) {
			return;
		}
		notifiers.publish(ServerEvent.of("server_started"));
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
		notifiers.publish(ServerEvent.of("server_stopping"));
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
		notifiers.publish(ServerEvent.player("join", player.getGameProfile().getName()));
	}

	public static void onPlayerLeave(ServerPlayer player) {
		if (config == null) {
			return;
		}
		notifiers.publish(ServerEvent.player("leave", player.getGameProfile().getName()));
	}

	public static void onDeath(LivingEntity entity, DamageSource source) {
		if (config != null && config.events.death && entity instanceof ServerPlayer player) {
			notifiers.publish(ServerEvent.death(player.getGameProfile().getName(),
					source.getLocalizedDeathMessage(player).getString()));
		}
	}

	/** Сообщение игрока в общий чат (текст уже без форматирования). */
	public static void onChat(ServerPlayer sender, String text) {
		if (config != null && config.events.chat) {
			notifiers.publish(ServerEvent.chat(sender.getGameProfile().getName(), text));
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
		notifiers.publish(ServerEvent.advancement(player.getGameProfile().getName(), display.getTitle().getString(),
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
		notifiers.stop();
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
