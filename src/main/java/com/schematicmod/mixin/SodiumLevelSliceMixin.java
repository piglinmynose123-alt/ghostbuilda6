package com.schematicmod.mixin;

import com.schematicmod.GhostBounds;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Sodium builds chunk meshes itself and never calls the vanilla block renderer, so the vanilla mixin does nothing there.
 * This makes Sodium's chunk builder see air where the ghost has a block. Does nothing if Sodium is missing or renamed it.
 */
@Pseudo
@Mixin(targets = "net.caffeinemc.mods.sodium.client.world.LevelSlice", remap = false)
public class SodiumLevelSliceMixin {
	@Inject(method = "getBlockState(III)Lnet/minecraft/class_2680;", at = @At("HEAD"), cancellable = true, remap = false, require = 0)
	private void schematicmod$hideXyz(int x, int y, int z, CallbackInfoReturnable<BlockState> cir) {
		if (GhostBounds.hides(x, y, z)) cir.setReturnValue(Blocks.AIR.getDefaultState());
	}

	@Inject(method = "method_8320(Lnet/minecraft/class_2338;)Lnet/minecraft/class_2680;", at = @At("HEAD"), cancellable = true, remap = false, require = 0)
	private void schematicmod$hidePos(BlockPos pos, CallbackInfoReturnable<BlockState> cir) {
		if (GhostBounds.hides(pos.getX(), pos.getY(), pos.getZ())) cir.setReturnValue(Blocks.AIR.getDefaultState());
	}
}
