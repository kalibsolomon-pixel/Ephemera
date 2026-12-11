package com.ephemera.mixin.client.visuals;

import com.ephemera.core.visuals.SmoothWaterVisionMath;
import com.ephemera.visuals.SmoothWaterVisionAccess;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.tags.FluidTags;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Captures the previous tick's {@code waterVisionTime} on {@link LocalPlayer} so
 * {@link WaterFogEnvironmentMixin} can interpolate underwater adaptation smoothly at display
 * refresh rate instead of stepping at 20 Hz.
 */
@Mixin(LocalPlayer.class)
public abstract class LocalPlayerWaterVisionMixin implements SmoothWaterVisionAccess {
	@Shadow private int waterVisionTime;

	@Unique private int ephemera$prevWaterVisionTime;

	@Inject(method = "aiStep", at = @At("HEAD"))
	private void ephemera$capturePrevWaterVisionTime(CallbackInfo ci) {
		this.ephemera$prevWaterVisionTime = this.waterVisionTime;
	}

	@Override
	public float ephemera$smoothWaterVision(float partialTick) {
		LocalPlayer self = (LocalPlayer) (Object) this;
		if (!self.isEyeInFluid(FluidTags.WATER)) {
			return 0.0f;
		}
		return SmoothWaterVisionMath.compute(this.ephemera$prevWaterVisionTime, this.waterVisionTime, partialTick);
	}
}
