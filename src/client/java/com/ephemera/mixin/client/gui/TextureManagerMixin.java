package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiItemBakingManager;
import com.ephemera.render.gui.GuiRetainedFrameInvalidator;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.renderer.texture.TextureManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(TextureManager.class)
abstract class TextureManagerMixin {
	@Inject(method = "tick", at = @At("TAIL"))
	private void ephemera$countTextureTick(CallbackInfo ci) {
		GuiItemBakingManager.onTextureTick();
	}

	@Inject(method = {"register", "release", "close"}, at = @At("HEAD"))
	private void ephemera$invalidateGuiRetainedOnTextureChange(CallbackInfo ci) {
		GuiRetainedFrameInvalidator.bump();
	}

	@ModifyReturnValue(method = "reload", at = @At("RETURN"))
	private CompletableFuture<Void> ephemera$invalidateGuiRetainedOnReloadComplete(CompletableFuture<Void> future) {
		GuiRetainedFrameInvalidator.bump();
		return future == null ? null : future.whenComplete((v, t) -> GuiRetainedFrameInvalidator.bump());
	}
}
