package com.ephemera.mixin.client.engine;

import com.ephemera.EphemeraCommon;
import com.ephemera.visuals.VisualsRuntime;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.textures.GpuTexture;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import org.joml.Vector4fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Skips the per-frame {@code entityOutlineTarget} clear and fullscreen blend pass when
 * {@link FeatureRenderDispatcher.PreparedFrame#hasAnyOutline()} is {@code false}.
 *
 * <p>Vanilla already gates the outline post-processing chain on {@code preparedFrame.hasAnyOutline()},
 * but still unconditionally clears {@code entityOutlineTarget} inside {@code addMainPass} and runs
 * {@code entityOutlineTarget.blitAndBlendToTexture(...)} in {@code doEntityOutline()} whenever a
 * player exists, adding one offscreen clear and one fullscreen render pass to every normal frame on
 * both Vulkan and OpenGL. On the very first frame any glowing entity or outline feature is present,
 * {@code hasAnyOutline()} is immediately {@code true}, so the target is cleared before outline draws
 * and composited identically. Stands down whenever an external shader pack is active.
 */
@Mixin(LevelRenderer.class)
abstract class LevelRendererOutlineFastMixin {
	@Unique private boolean ephemera$hasOutlineThisFrame = true;

	@ModifyExpressionValue(
		method = "render",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher;prepareFrame(Lnet/minecraft/client/renderer/SubmitNodeStorage;)Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;"
		)
	)
	private FeatureRenderDispatcher.PreparedFrame ephemera$trackPreparedOutlines(FeatureRenderDispatcher.PreparedFrame frame) {
		this.ephemera$hasOutlineThisFrame = frame != null && frame.hasAnyOutline();
		return frame;
	}

	@WrapWithCondition(
		method = "lambda$addMainPass$0",
		at = @At(
			value = "INVOKE",
			target = "Lcom/mojang/blaze3d/systems/CommandEncoder;clearColorAndDepthTextures(Lcom/mojang/blaze3d/textures/GpuTexture;Lorg/joml/Vector4fc;Lcom/mojang/blaze3d/textures/GpuTexture;D)V"
		)
	)
	private boolean ephemera$skipUnusedOutlineClear(CommandEncoder encoder, GpuTexture color, Vector4fc clearColor, GpuTexture depth, double clearDepth) {
		return this.ephemera$hasOutlineThisFrame
			|| !EphemeraCommon.config().engineIdleShortCircuits
			|| VisualsRuntime.externalShadersActive();
	}

	@Inject(method = "doEntityOutline", at = @At("HEAD"), cancellable = true)
	private void ephemera$skipUnusedOutlineBlit(CallbackInfo ci) {
		if (!this.ephemera$hasOutlineThisFrame
			&& EphemeraCommon.config().engineIdleShortCircuits
			&& !VisualsRuntime.externalShadersActive()) {
			ci.cancel();
		}
	}
}
