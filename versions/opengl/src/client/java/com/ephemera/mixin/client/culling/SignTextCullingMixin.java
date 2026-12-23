package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.BlockStateCullingManager;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.blockentity.AbstractSignRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(AbstractSignRenderer.class)
abstract class SignTextCullingMixin {
	@Inject(method = "submitSignText", at = @At("HEAD"), cancellable = true)
	private void ephemera$text(CallbackInfo ci, @Local(argsOnly = true) PoseStack pose) {
		if (BlockStateCullingManager.textFacingAway(pose.last().pose())) ci.cancel();
	}
}
