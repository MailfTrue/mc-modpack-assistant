package dev.modpack.bridge.forge;

import dev.modpack.bridge.Platform;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.forgespi.language.IModInfo;
import net.minecraftforge.items.IItemHandler;

/** API Forge для общего кода: FML (пути, моды) и capability IItemHandler (хранилища модов). */
final class ForgePlatform implements Platform {
	@Override
	public String name() {
		return "Forge";
	}

	@Override
	public Path gameDir() {
		return FMLPaths.GAMEDIR.get();
	}

	@Override
	public Path configDir() {
		return FMLPaths.CONFIGDIR.get();
	}

	@Override
	public boolean isModLoaded(String id) {
		return ModList.get().isLoaded(id);
	}

	@Override
	public String modVersion(String id) {
		return ModList.get().getModContainerById(id)
				.map(c -> c.getModInfo().getVersion().toString()).orElse("?");
	}

	@Override
	public List<ModInfo> mods() {
		List<ModInfo> out = new ArrayList<>();
		for (IModInfo mod : ModList.get().getMods()) {
			out.add(new ModInfo(mod.getModId(), mod.getDisplayName(), mod.getVersion().toString()));
		}
		return out;
	}

	@Override
	public boolean hasItemStorage(ServerLevel level, BlockPos pos, BlockState state, BlockEntity blockEntity) {
		return blockEntity.getCapability(ForgeCapabilities.ITEM_HANDLER, null).isPresent();
	}

	@Override
	public Map<String, Long> storedItems(ServerLevel level, BlockPos pos, BlockState state, BlockEntity blockEntity) {
		// Сторона null — всё содержимое блока, как у Fabric без указания стороны.
		IItemHandler handler = blockEntity.getCapability(ForgeCapabilities.ITEM_HANDLER, null).orElse(null);
		if (handler == null) {
			return null;
		}
		Map<String, Long> items = new LinkedHashMap<>();
		for (int slot = 0; slot < handler.getSlots(); slot++) {
			ItemStack stack = handler.getStackInSlot(slot);
			if (!stack.isEmpty()) {
				items.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
			}
		}
		return items;
	}
}
