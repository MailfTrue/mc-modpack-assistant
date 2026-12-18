package dev.modpack.bridge;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/**
 * То, чем Fabric и Forge отличаются для общего кода: пути, список модов и доступ к хранилищам блоков.
 * Реализуют модули загрузчиков (FabricPlatform, ForgePlatform) и передают в {@link ModpackBridge#init}.
 */
public interface Platform {
	/** «Fabric» или «Forge» — для логов. */
	String name();

	/** Папка сервера. */
	Path gameDir();

	Path configDir();

	boolean isModLoaded(String id);

	/** Версия мода или «?». */
	String modVersion(String id);

	/** Моды сервера без вложенных библиотек (jar-in-jar) — для выгрузки mods.json. */
	List<ModInfo> mods();

	/** Есть ли у блока хранилище предметов в API загрузчика (Fabric Transfer API, Forge IItemHandler). Не читает содержимое. */
	boolean hasItemStorage(ServerLevel level, BlockPos pos, BlockState state, BlockEntity blockEntity);

	/** Содержимое хранилища блока: id предмета → количество; null — хранилища в API загрузчика нет. Серверный поток. */
	Map<String, Long> storedItems(ServerLevel level, BlockPos pos, BlockState state, BlockEntity blockEntity);

	record ModInfo(String id, String name, String version) {
	}
}
