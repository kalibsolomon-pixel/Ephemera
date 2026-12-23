package com.ephemera.mixin.client.culling;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.culling.DrawDistanceLimits;
import com.ephemera.render.culling.EntityOcclusionManager;
import com.ephemera.visuals.VisualsRuntime;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.culling.Frustum;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** One frame of the culling and draw distance checks. */
@Mixin(LevelRenderer.class)
abstract class LevelExtractorCullingMixin {
	@Shadow public abstract int countRenderedSections();

	@Inject(method = "extractLevel", at = @At("HEAD"))
	private void ephemera$begin(DeltaTracker tracker, Camera camera, float partialTick, CallbackInfo ci) {
		ephemera$beginFrame(camera, camera.getCullFrustum());
	}

	@Inject(method = "extractLevel", at = @At("RETURN"))
	private void ephemera$end(CallbackInfo ci) {
		EntityOcclusionManager.endFrame(EphemeraCommon.config().diagnosticsHudOverlay ? this.countRenderedSections() : 0);
	}

	@Unique
	private static void ephemera$beginFrame(Camera camera, Frustum frustum) {
		EntityOcclusionManager.beginFrame(camera, frustum);
		var at = camera.position();
		DrawDistanceLimits.beginFrame(EphemeraCommon.config(), at.x, at.y, at.z);
		VisualsRuntime.tickFrame(EntityOcclusionManager.frameTimeNs());
	}

	@Inject(method = "setLevel", at = @At("HEAD"))
	private void ephemera$world(ClientLevel level, CallbackInfo ci) {
		EntityOcclusionManager.reset(level);
	}
}
