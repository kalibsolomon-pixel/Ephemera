package com.ephemera.mixin.client.culling;

import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Evaluates vanilla's first-person camera-entity and non-camera local-player exclusions BEFORE
 * calling 26.3+'s 7-argument {@code LevelExtractor#isEntityVisible}, avoiding
 * {@code EntityRenderDispatcher.getRenderer(localPlayer)} and {@code AbstractClientPlayer.getSkin()}
 * lookups for an entity that will immediately be skipped. Zero-allocation primitive redirect.
 */
@Mixin(LevelExtractor.class)
public abstract class LevelExtractorCameraEntityFastMixin {
	@Shadow public abstract boolean isEntityVisible(Entity entity, Frustum frustum, double camX, double camY, double camZ, float partialTick, long frameTime);
	@Unique private Entity ephemera$extractCamEntity;
	@Unique private boolean ephemera$extractSkipCamEntity;

	@Inject(method = "extractVisibleEntities", at = @At("HEAD"))
	private void ephemera$beginCameraCheck(Camera camera, Frustum frustum, DeltaTracker tracker,
										   LevelRenderState state, CallbackInfo ci) {
		Entity camEntity = camera != null ? camera.entity() : null;
		this.ephemera$extractCamEntity = camEntity;
		this.ephemera$extractSkipCamEntity = camEntity != null && !camera.isDetached()
			&& !(camEntity instanceof LivingEntity living && living.isSleeping());
	}

	@Inject(method = "extractVisibleEntities", at = @At("RETURN"))
	private void ephemera$endCameraCheck(CallbackInfo ci) {
		this.ephemera$extractCamEntity = null;
		this.ephemera$extractSkipCamEntity = false;
	}

	@Redirect(
		method = "extractVisibleEntities",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/extract/LevelExtractor;isEntityVisible(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/culling/Frustum;DDDFJ)Z"
		)
	)
	private boolean ephemera$skipUnrenderedCameraEntity(
		LevelExtractor self, Entity entity, Frustum frustum, double camX, double camY, double camZ, float partialTick, long frameTime
	) {
		Entity camEntity = this.ephemera$extractCamEntity;
		if (entity == camEntity && this.ephemera$extractSkipCamEntity) {
			return false;
		}
		if (entity instanceof LocalPlayer && camEntity != entity) {
			return false;
		}
		return this.isEntityVisible(entity, frustum, camX, camY, camZ, partialTick, frameTime);
	}
}
