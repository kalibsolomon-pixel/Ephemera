package com.ephemera.mixin.client.visuals;

import com.ephemera.core.visuals.SmoothLightmapMath;
import com.ephemera.visuals.SmoothLightmapAccess;
import com.ephemera.visuals.VisualsRuntime;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.LightmapRenderStateExtractor;
import net.minecraft.util.Mth;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Interpolates torch flicker between ticks and re-arms {@code needsUpdate} whenever
 * {@code partialTick} advances so Warden darkness pulses, night-vision fades, dawn/dusk transitions,
 * and torchlight update smoothly at display refresh rate instead of stepping at 20 Hz.
 */
@Mixin(LightmapRenderStateExtractor.class)
public abstract class LightmapExtractorSmoothingMixin implements SmoothLightmapAccess {
	@Shadow private boolean needsUpdate;
	@Shadow private float blockLightFlicker;

	@Unique private float ephemera$prevFlicker;
	@Unique private boolean ephemera$flickerInitialized;
	@Unique private float ephemera$lastPartialTick = Float.NaN;

	@Override
	public void ephemera$prepareSmoothExtract(float partialTick) {
		if (this.needsUpdate || partialTick != this.ephemera$lastPartialTick) {
			this.needsUpdate = true;
			this.ephemera$lastPartialTick = partialTick;
		}
	}

	@Inject(method = "tick", at = @At("HEAD"))
	private void ephemera$capturePreviousFlicker(CallbackInfo ci) {
		this.ephemera$prevFlicker = this.blockLightFlicker;
		this.ephemera$flickerInitialized = true;
	}

	@ModifyExpressionValue(
		method = "extract",
		at = @At(
			value = "FIELD",
			target = "Lnet/minecraft/client/renderer/LightmapRenderStateExtractor;blockLightFlicker:F",
			opcode = Opcodes.GETFIELD
		)
	)
	private float ephemera$interpolateFlicker(float current, @Local(argsOnly = true) float partialTick) {
		if (!this.ephemera$flickerInitialized || !VisualsRuntime.smoothLightmap()) {
			return current;
		}
		return Mth.lerp(partialTick, this.ephemera$prevFlicker, current);
	}

	@ModifyArg(
		method = "extract",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/LightmapRenderStateExtractor;calculateDarknessScale(Lnet/minecraft/world/entity/LivingEntity;FF)F"
		),
		index = 2
	)
	private float ephemera$forwardDarknessPulsePhase(float partialTick) {
		if (!VisualsRuntime.smoothLightmap()) {
			return partialTick;
		}
		return SmoothLightmapMath.darknessPulseArg(partialTick);
	}
}
