package dev.modpack.bridge.fabric.mixin;

import dev.modpack.bridge.ModpackBridge;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * В Fabric API 1.20.1 нет события достижений: ловим момент, когда award() завершает достижение.
 * (В Forge то же даёт AdvancementEvent.AdvancementEarnEvent.)
 */
@Mixin(PlayerAdvancements.class)
public abstract class PlayerAdvancementsMixin {
	@Shadow
	private ServerPlayer player;

	@Shadow
	public abstract AdvancementProgress getOrStartProgress(Advancement advancement);

	// award() вызывается только из серверного потока, поэтому хватает поля.
	@Unique
	private boolean modpackBridge$wasDone;

	@Inject(method = "award", at = @At("HEAD"))
	private void modpackBridge$beforeAward(Advancement advancement, String criterion, CallbackInfoReturnable<Boolean> cir) {
		modpackBridge$wasDone = getOrStartProgress(advancement).isDone();
	}

	@Inject(method = "award", at = @At("RETURN"))
	private void modpackBridge$afterAward(Advancement advancement, String criterion, CallbackInfoReturnable<Boolean> cir) {
		if (!modpackBridge$wasDone && getOrStartProgress(advancement).isDone()) {
			ModpackBridge.onAdvancement(player, advancement);
		}
	}
}
