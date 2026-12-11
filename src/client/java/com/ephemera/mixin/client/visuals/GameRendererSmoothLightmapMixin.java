package com.ephemera.mixin.client.visuals;

import com.ephemera.core.visuals.SmoothLightmapMath;
import com.ephemera.visuals.SmoothLightmapAccess;
import com.ephemera.visuals.VisualsRuntime;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LightmapRenderStateExtractor;
import net.minecraft.client.renderer.state.LightmapRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Feeds live {@code partialTick} into {@link LightmapRenderStateExtractor#extract} instead of
 * vanilla's hardcoded {@code 1.0f} so lightmap transitions glide at full refresh rate.
 */
@Mixin(GameRenderer.class)
public abstract class GameRendererSmoothLightmapMixin {
	@Shadow @Final private Minecraft minecraft;

	@WrapOperation(
		method = "extract",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/LightmapRenderStateExtractor;extract(Lnet/minecraft/client/renderer/state/LightmapRenderState;F)V"
		)
	)
	private void ephemera$extractSmoothLightmap(
		LightmapRenderStateExtractor extractor,
		LightmapRenderState state,
		float vanillaPartialTick,
		Operation<Void> original,
		@Local(argsOnly = true) DeltaTracker deltaTracker
	) {
		if (VisualsRuntime.smoothLightmap()
			&& this.minecraft.level != null
			&& this.minecraft.player != null
			&& extractor instanceof SmoothLightmapAccess access) {
			float pt = SmoothLightmapMath.quantizePartialTick(deltaTracker.getGameTimeDeltaPartialTick(false));
			access.ephemera$prepareSmoothExtract(pt);
			original.call(extractor, state, pt);
			return;
		}
		original.call(extractor, state, vanillaPartialTick);
	}
}
