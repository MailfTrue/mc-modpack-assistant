package dev.modpack.bridge.fabric;

import dev.modpack.bridge.Platform;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.fabricmc.fabric.api.transfer.v1.item.ItemStorage;
import net.fabricmc.fabric.api.transfer.v1.item.ItemVariant;
import net.fabricmc.fabric.api.transfer.v1.storage.Storage;
import net.fabricmc.fabric.api.transfer.v1.storage.StorageView;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/** API Fabric для общего кода: Fabric Loader (пути, моды) и Transfer API (хранилища модов). */
final class FabricPlatform implements Platform {
	@Override
	public String name() {
		return "Fabric";
	}

	@Override
	public Path gameDir() {
		return FabricLoader.getInstance().getGameDir();
	}

	@Override
	public Path configDir() {
		return FabricLoader.getInstance().getConfigDir();
	}

	@Override
	public boolean isModLoaded(String id) {
		return FabricLoader.getInstance().isModLoaded(id);
	}

	@Override
	public String modVersion(String id) {
		return FabricLoader.getInstance().getModContainer(id)
				.map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("?");
	}

	@Override
	public List<ModInfo> mods() {
		List<ModInfo> out = new ArrayList<>();
		for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
			if (mod.getContainingMod().isEmpty()) { // вложенные библиотеки (jar-in-jar) не нужны
				out.add(new ModInfo(mod.getMetadata().getId(), mod.getMetadata().getName(),
						mod.getMetadata().getVersion().getFriendlyString()));
			}
		}
		return out;
	}

	@Override
	public boolean hasItemStorage(ServerLevel level, BlockPos pos, BlockState state, BlockEntity blockEntity) {
		return ItemStorage.SIDED.find(level, pos, state, blockEntity, null) != null;
	}

	@Override
	public Map<String, Long> storedItems(ServerLevel level, BlockPos pos, BlockState state, BlockEntity blockEntity) {
		Storage<ItemVariant> storage = ItemStorage.SIDED.find(level, pos, state, blockEntity, null);
		if (storage == null) {
			return null;
		}
		Map<String, Long> items = new LinkedHashMap<>();
		for (StorageView<ItemVariant> view : storage) {
			if (!view.isResourceBlank() && view.getAmount() > 0) {
				String id = BuiltInRegistries.ITEM.getKey(view.getResource().getItem()).toString();
				items.merge(id, view.getAmount(), Long::sum);
			}
		}
		return items;
	}
}
