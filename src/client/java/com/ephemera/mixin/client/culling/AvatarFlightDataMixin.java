package com.ephemera.mixin.client.culling;

import com.ephemera.mixin.ClientMixinIntrospection;
import net.minecraft.client.renderer.entity.player.AvatarRenderer;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.world.entity.Avatar;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The roll of an elytra flight is worked out for every player, but only gliding ones are turned by it. */
@Mixin(AvatarRenderer.class)
abstract class AvatarFlightDataMixin {
	/** 0 until known, 1 when the shortcut may be used, 2 when another mod changes this renderer. */
	@Unique private static int ephemera$flightGate;

	@Inject(method = "extractFlightData", at = @At("HEAD"), cancellable = true)
	private void ephemera$onlyWhileGliding(Avatar entity, AvatarRenderState state, float partialTicks, CallbackInfo ci) {
		if (state.isFallFlying) return;
		if (ephemera$flightGate == 0) {
			ephemera$flightGate = ClientMixinIntrospection.hasForeignMethodHooks(AvatarRenderer.class) ? 2 : 1;
		}
		if (ephemera$flightGate == 2) return;
		state.fallFlyingTimeInTicks = entity.getFallFlyingTicks() + partialTicks;
		state.shouldApplyFlyingYRot = false;
		state.flyingYRot = 0.0F;
		ci.cancel();
	}
}
