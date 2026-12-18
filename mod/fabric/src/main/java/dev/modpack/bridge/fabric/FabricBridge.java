package dev.modpack.bridge.fabric;

import dev.modpack.bridge.ModpackBridge;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;

/** Точка входа Fabric: подписка на события Fabric API и передача их в общее ядро {@link ModpackBridge}. */
public final class FabricBridge implements DedicatedServerModInitializer {
	@Override
	public void onInitializeServer() {
		if (!ModpackBridge.init(new FabricPlatform())) {
			return;
		}
		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
				ModpackBridge.registerCommands(dispatcher));

		ServerLifecycleEvents.SERVER_STARTING.register(ModpackBridge::onServerStarting);
		ServerLifecycleEvents.SERVER_STARTED.register(ModpackBridge::onServerStarted);
		ServerLifecycleEvents.END_DATA_PACK_RELOAD.register((server, resources, success) ->
				ModpackBridge.onDataPackReload(server, success));
		ServerLifecycleEvents.SERVER_STOPPING.register(ModpackBridge::onServerStopping);
		ServerLifecycleEvents.SERVER_STOPPED.register(ModpackBridge::onServerStopped);

		ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> ModpackBridge.onPlayerJoin(handler.getPlayer()));
		ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> ModpackBridge.onPlayerLeave(handler.getPlayer()));
		ServerLivingEntityEvents.AFTER_DEATH.register(ModpackBridge::onDeath);
		ServerMessageEvents.CHAT_MESSAGE.register((message, sender, params) ->
				ModpackBridge.onChat(sender, message.decoratedContent().getString()));

		ServerTickEvents.END_SERVER_TICK.register(ModpackBridge::onServerTick);
		ServerEntityEvents.ENTITY_LOAD.register((entity, level) -> {
			if (ModpackBridge.isLeftoverEntity(entity)) {
				entity.discard();
			}
		});
		// Достижения — через миксин PlayerAdvancementsMixin: в Fabric API 1.20.1 такого события нет.
	}
}
