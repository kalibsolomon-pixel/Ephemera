package com.ephemera.mixin.client.visuals;

import com.ephemera.visuals.AoContrast;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.QuadInstance;
import net.minecraft.client.renderer.block.BlockModelLighter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Contrast/gamma polish on the four corner shades smooth lighting computes per quad. Runs just
 * before vanilla multiplies in the directional face shade (the method's single trailing
 * {@code scaleColor} call), so the curve sees pure occlusion and un-occluded walls and ceilings
 * are not darkened as if they were occluded corners. Uses {@link WrapOperation} rather than
 * {@code @Inject} to avoid allocating a {@code CallbackInfo} on every smooth-lit block quad on
 * chunk-builder threads.
 */
@Mixin(BlockModelLighter.class)
public abstract class BlockModelLighterAoMixin {
	@WrapOperation(
		method = "prepareQuadAmbientOcclusion",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/QuadInstance;scaleColor(F)V")
	)
	private void ephemera$aoContrast(QuadInstance instance, float shade, Operation<Void> original) {
		AoContrast.apply(instance);
		original.call(instance, shade);
	}
}
