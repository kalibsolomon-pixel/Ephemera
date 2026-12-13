package com.ephemera.mixin.client.visuals;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.visuals.CameraTransition;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/** Only replace the rendered eye height. Vanilla retains its own tick state. */
@Mixin(Camera.class)
public abstract class CameraSmoothEyeHeightMixin {
	@Shadow @Final private Minecraft minecraft;
	@Shadow private Entity entity;

	@Unique private final CameraTransition ephemera$eye = new CameraTransition();

	@ModifyExpressionValue(
		method = "alignWithEntity",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/util/Mth;lerp(FFF)F")
	)
	private float ephemera$smoothEyeHeight(float original, float partialTick) {
		if (!EphemeraCommon.config().visualSmoothEyeHeight || entity == null) {
			ephemera$eye.reset();
			return original;
		}
		return ephemera$eye.sample(System.identityHashCode(entity), entity.tickCount, partialTick,
			entity.getEyeHeight(), minecraft.isPaused());
	}
}
