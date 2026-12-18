package dev.modpack.bridge.forge;

import dev.modpack.bridge.ModpackBridge;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.OnDatapackSyncEvent;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.ServerChatEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.EntityJoinLevelEvent;
import net.minecraftforge.event.entity.living.LivingDeathEvent;
import net.minecraftforge.event.entity.player.AdvancementEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStartingEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.IExtensionPoint;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.network.NetworkConstants;
import net.minecraftforge.api.distmarker.Dist;

/** Точка входа Forge: подписка на события Forge и передача их в общее ядро {@link ModpackBridge}. */
@Mod(ModpackBridge.MOD_ID)
public final class ForgeBridge {
	public ForgeBridge() {
		// Мод только серверный: клиент без него пускается на сервер, клиент с ним не ждёт его от сервера.
		ModLoadingContext.get().registerExtensionPoint(IExtensionPoint.DisplayTest.class,
				() -> new IExtensionPoint.DisplayTest(() -> NetworkConstants.IGNORESERVERONLY, (version, fromServer) -> true));
		if (FMLEnvironment.dist != Dist.DEDICATED_SERVER || !ModpackBridge.init(new ForgePlatform())) {
			return;
		}
		IEventBus bus = MinecraftForge.EVENT_BUS;
		bus.addListener((RegisterCommandsEvent e) -> ModpackBridge.registerCommands(e.getDispatcher()));

		bus.addListener((ServerStartingEvent e) -> ModpackBridge.onServerStarting(e.getServer()));
		bus.addListener((ServerStartedEvent e) -> ModpackBridge.onServerStarted(e.getServer()));
		bus.addListener((ServerStoppingEvent e) -> ModpackBridge.onServerStopping(e.getServer()));
		bus.addListener((ServerStoppedEvent e) -> ModpackBridge.onServerStopped(e.getServer()));
		// После /reload датапаки рассылаются всем сразу (игрок не указан); при входе игрока — только ему.
		bus.addListener((OnDatapackSyncEvent e) -> {
			if (e.getPlayer() == null) {
				ModpackBridge.onDataPackReload(e.getPlayerList().getServer(), true);
			}
		});

		bus.addListener((PlayerEvent.PlayerLoggedInEvent e) -> {
			if (e.getEntity() instanceof ServerPlayer player) {
				ModpackBridge.onPlayerJoin(player);
			}
		});
		bus.addListener((PlayerEvent.PlayerLoggedOutEvent e) -> {
			if (e.getEntity() instanceof ServerPlayer player) {
				ModpackBridge.onPlayerLeave(player);
			}
		});
		// Последними и без отменённых: смерть, которую отменил другой мод, и заглушённый чат не публикуем.
		bus.addListener(EventPriority.LOWEST, false, LivingDeathEvent.class,
				e -> ModpackBridge.onDeath(e.getEntity(), e.getSource()));
		bus.addListener(EventPriority.LOWEST, false, ServerChatEvent.class,
				e -> ModpackBridge.onChat(e.getPlayer(), e.getMessage().getString()));
		bus.addListener((AdvancementEvent.AdvancementEarnEvent e) -> {
			if (e.getEntity() instanceof ServerPlayer player) {
				ModpackBridge.onAdvancement(player, e.getAdvancement());
			}
		});

		bus.addListener((TickEvent.ServerTickEvent e) -> {
			if (e.phase == TickEvent.Phase.END) {
				ModpackBridge.onServerTick(e.getServer());
			}
		});
		bus.addListener((EntityJoinLevelEvent e) -> {
			if (!e.getLevel().isClientSide() && ModpackBridge.isLeftoverEntity(e.getEntity())) {
				e.setCanceled(true);
			}
		});
	}
}
