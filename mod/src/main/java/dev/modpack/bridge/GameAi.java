package dev.modpack.bridge;

import com.google.gson.JsonObject;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.modpack.bridge.game.GameQuestions;
import dev.modpack.bridge.knowledge.KnowledgeIndex;
import dev.modpack.bridge.knowledge.LiveFormat;
import dev.modpack.bridge.llm.Assistant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.locale.Language;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** /ai в игре: вопрос с контекстом игрока → LLM (в рабочем потоке) → ответ всем в чат (в серверном). */
public final class GameAi {
	private static final Logger LOG = LoggerFactory.getLogger("modpack-bridge/game");
	private static final int MAX_QUESTION = 500;
	private static final int MAX_NBT = 400;
	private static final int MAX_STORED_ANSWERS = 200;
	private static final long ME_BLOCK_TTL_MS = 15 * 60 * 1000;

	/** null — ИИ не настроен. */
	private final GameQuestions questions;
	private final Executor worker;
	private final KnowledgeIndex knowledge;
	private MinecraftServer server;
	/** Игроки, чей вопрос ещё обрабатывается (null — консоль). Только серверный поток. */
	private final Set<UUID> pending = new HashSet<>();
	private boolean consolePending;
	/** Вопросы в ожидании ответа и последние ответы — для книги «открыть ответ». Серверный поток. */
	private final Map<String, String> questionTexts = new HashMap<>();
	private final Map<String, String[]> answers = new LinkedHashMap<>(16, 0.75f, false) {
		@Override
		protected boolean removeEldestEntry(Map.Entry<String, String[]> eldest) {
			return size() > MAX_STORED_ANSWERS;
		}
	};
	/** Последний ME-блок, на который игрок смотрел при /ai: так ИИ находит «эту» ME-сеть. Только серверный поток. */
	private final Map<UUID, SeenBlock> meBlocks = new HashMap<>();

	private record SeenBlock(GlobalPos pos, long at) {
	}

	public GameAi(GameQuestions questions, Executor worker, KnowledgeIndex knowledge) {
		this.questions = questions;
		this.worker = worker;
		this.knowledge = knowledge;
	}

	public void setServer(MinecraftServer server) {
		this.server = server;
	}

	public void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		// /ai re <id> <вопрос> — продолжить конкретный разговор (подставляется кнопкой «уточнить» под ответом).
		dispatcher.register(Commands.literal("ai")
				.then(Commands.literal("book").then(Commands.argument("id", StringArgumentType.word())
						.executes(this::openBook)))
				.then(Commands.literal("re").then(Commands.argument("id", StringArgumentType.word())
						.then(Commands.argument("question", StringArgumentType.greedyString())
								.executes(ctx -> ask(ctx, StringArgumentType.getString(ctx, "id"))))))
				.then(Commands.argument("question", StringArgumentType.greedyString()).executes(ctx -> ask(ctx, null))));
	}

	private int ask(CommandContext<CommandSourceStack> ctx, String continueId) {
		CommandSourceStack source = ctx.getSource();
		ServerPlayer player = source.getPlayer();
		String question = StringArgumentType.getString(ctx, "question").strip();
		if (question.length() > MAX_QUESTION) {
			question = question.substring(0, MAX_QUESTION);
		}
		if (questions == null) {
			source.sendFailure(GameText.aiNotice("ИИ не настроен: добавь ключ API в config/modpack-bridge.json (llm.apiKey)."));
			return 0;
		}
		UUID uuid = player != null ? player.getUUID() : null;
		if (uuid != null ? pending.contains(uuid) : consolePending) {
			source.sendFailure(GameText.aiNotice("Подожди, я ещё думаю над прошлым вопросом."));
			return 0;
		}
		String name = player != null ? player.getGameProfile().getName() : "Console";
		// Короткий id: он попадает в команду /ai re <id> из кнопки «уточнить».
		String id = UUID.randomUUID().toString().substring(0, 8);
		if (uuid != null) {
			pending.add(uuid);
		} else {
			consolePending = true;
		}
		questionTexts.put(id, question);

		JsonObject context = null;
		JsonObject inventory = null;
		if (player != null) {
			rememberMeBlock(player);
			try {
				context = context(player);
			} catch (Exception | LinkageError e) {
				// контекст — бонус; вопрос уйдёт и без него
			}
			try {
				// Инвентарь прикладываем к каждому вопросу: мгновенный запрос, ИИ не тратит на него ход.
				inventory = InventoryExport.of(player);
			} catch (Exception | LinkageError e) {
				LOG.warn("игра: не удалось получить инвентарь {}: {}", name, e.toString());
			}
		}
		GameQuestions.Request request = new GameQuestions.Request(id, name,
				uuid != null ? uuid.toString() : name, question, context, continueId);
		JsonObject inventoryData = inventory;
		MinecraftServer s = source.getServer();
		worker.execute(() -> {
			String inventoryText = "";
			if (inventoryData != null) {
				try {
					inventoryText = LiveFormat.formatInventory(inventoryData, knowledge.names(LiveFormat.inventoryIds(inventoryData)));
				} catch (RuntimeException e) {
					LOG.warn("игра: не удалось отформатировать инвентарь: {}", e.toString());
				}
			}
			try {
				questions.handle(request, inventoryText, text -> s.execute(() -> onAnswer(id, uuid, text)));
			} catch (RuntimeException e) {
				LOG.error("игра: ошибка обработки вопроса", e);
				s.execute(() -> onAnswer(id, uuid, Assistant.ERROR_TEXT));
			}
		});

		s.getPlayerList().broadcastSystemMessage(GameText.question(name, question), false);
		return 1;
	}

	private int openBook(CommandContext<CommandSourceStack> ctx) throws CommandSyntaxException {
		ServerPlayer player = ctx.getSource().getPlayerOrException();
		String[] entry = answers.get(StringArgumentType.getString(ctx, "id"));
		if (entry == null) {
			ctx.getSource().sendFailure(BookView.expired());
			return 0;
		}
		BookView.open(player, entry[0], entry[1]);
		return 1;
	}

	/** ME-блок, на который игрок недавно смотрел при /ai (или null). Серверный поток. */
	public GlobalPos recentMeBlock(UUID player) {
		SeenBlock seen = meBlocks.get(player);
		return seen != null && System.currentTimeMillis() - seen.at() < ME_BLOCK_TTL_MS ? seen.pos() : null;
	}

	private void rememberMeBlock(ServerPlayer player) {
		if (!FabricLoader.getInstance().isModLoaded("ae2")) {
			return;
		}
		try {
			HitResult hit = player.pick(6.0, 0.0f, false);
			if (hit instanceof BlockHitResult blockHit && hit.getType() == HitResult.Type.BLOCK
					&& Ae2Access.isGridBlock(player.serverLevel(), blockHit.getBlockPos())) {
				GlobalPos pos = GlobalPos.of(player.level().dimension(), blockHit.getBlockPos());
				meBlocks.put(player.getUUID(), new SeenBlock(pos, System.currentTimeMillis()));
			}
		} catch (Exception | LinkageError ignored) {
			// без запоминания блока — ИИ попробует беспроводной терминал
		}
	}

	/** Ответ готов (серверный поток). */
	private void onAnswer(String id, UUID uuid, String text) {
		if (uuid != null) {
			pending.remove(uuid);
		} else {
			consolePending = false;
		}
		answers.put(id, new String[] {questionTexts.remove(id), text});
		if (server != null) {
			server.getPlayerList().broadcastSystemMessage(GameText.answer(text, id), false);
		}
	}

	private static JsonObject context(ServerPlayer player) {
		JsonObject ctx = new JsonObject();
		ctx.addProperty("dimension", player.level().dimension().location().toString());
		BlockPos pos = player.blockPosition();
		ctx.addProperty("position", pos.getX() + " " + pos.getY() + " " + pos.getZ());
		player.level().getBiome(pos).unwrapKey().ifPresent(key -> ctx.addProperty("biome", key.location().toString()));
		addItem(ctx, "main_hand", player.getMainHandItem());
		addItem(ctx, "off_hand", player.getOffhandItem());
		HitResult hit = player.pick(6.0, 0.0f, false);
		if (hit.getType() == HitResult.Type.BLOCK && hit instanceof BlockHitResult blockHit) {
			BlockState state = player.level().getBlockState(blockHit.getBlockPos());
			JsonObject block = new JsonObject();
			block.addProperty("id", BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
			block.addProperty("name", Language.getInstance().getOrDefault(state.getBlock().getDescriptionId()));
			ctx.add("looking_at_block", block);
		}
		ctx.addProperty("health", Math.round(player.getHealth()) + "/" + Math.round(player.getMaxHealth()));
		ctx.addProperty("xp_level", player.experienceLevel);
		return ctx;
	}

	private static void addItem(JsonObject ctx, String key, ItemStack stack) {
		if (stack.isEmpty()) {
			return;
		}
		JsonObject item = new JsonObject();
		String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
		item.addProperty("id", id);
		// Своё имя (с наковальни) getHoverName берёт из NBT, не вызывая код предмета; иначе — по языковому файлу.
		item.addProperty("name", stack.hasCustomHoverName() ? stack.getHoverName().getString() : Safe.name(stack.getItem(), id));
		item.addProperty("count", stack.getCount());
		if (stack.getTag() != null) {
			String nbt = stack.getTag().toString();
			item.addProperty("nbt", nbt.length() > MAX_NBT ? nbt.substring(0, MAX_NBT) + "…" : nbt);
		}
		ctx.add(key, item);
	}
}
