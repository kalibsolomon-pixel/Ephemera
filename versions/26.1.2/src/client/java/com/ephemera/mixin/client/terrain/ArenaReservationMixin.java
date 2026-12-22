package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.ArenaTerrain;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * The game reserves 128 MB for each layer up front. With the solid and cutout layers in arenas, theirs
 * would stay empty, so they get the smallest size it accepts. They still grow if sections ever go there.
 */
@Mixin(SectionRenderDispatcher.class)
abstract class ArenaReservationMixin {
	@ModifyArg(method = "lambda$new$0", index = 2, at = @At(value = "INVOKE", ordinal = 0,
		target = "Lcom/mojang/blaze3d/vertex/UberGpuBuffer;<init>(Ljava/lang/String;IIILcom/mojang/blaze3d/systems/GpuDevice;ILcom/mojang/blaze3d/GraphicsWorkarounds;)V"))
	private static int ephemera$reserveLess(int bytes, @Local(argsOnly = true) ChunkSectionLayer layer) {
		return layer != ChunkSectionLayer.TRANSLUCENT && ArenaTerrain.enabled() ? Math.min(bytes, 32 << 20) : bytes;
	}
}
