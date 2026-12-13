package com.ephemera.mixin.client.visuals;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.visuals.CameraTransition;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/** Only replace the rendered FOV modifier. Vanilla retains its own tick state. */
@Mixin(Camera.class)
public abstract class CameraSmoothFovMixin {
	@Shadow @Final private Minecraft minecraft;

	@Unique private final CameraTransition ephemera$fov = new CameraTransition();

	@ModifyExpressionValue(
		method = "calculateFov",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/util/Mth;lerp(FFF)F")
	)
	private float ephemera$smoothFov(float original, float partialTick) {
		if (!EphemeraCommon.config().visualSmoothFov
				|| !(minecraft.getCameraEntity() instanceof AbstractClientPlayer player)) {
			ephemera$fov.reset();
			return original;
		}
		boolean firstPerson = minecraft.options.getCameraType().isFirstPerson();
		float scale = minecraft.options.fovEffectScale().get().floatValue();
		float target = player.getFieldOfViewModifier(firstPerson, scale);
		return ephemera$fov.sample(System.identityHashCode(player), player.tickCount, partialTick,
			CameraTransition.clampFov(target), minecraft.isPaused());
	}
}
