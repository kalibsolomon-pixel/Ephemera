package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.DrawList;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.opengl.GlCommandEncoder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(GlCommandEncoder.class)
abstract class MultiDrawMixin {
	@WrapOperation(method = "drawFromBuffers", at = @At(value = "INVOKE",
		target = "Lcom/mojang/blaze3d/opengl/GlStateManager;_drawElements(IIIJ)V"))
	private void ephemera$multiDraw(int mode, int count, int type, long offset, Operation<Void> original) {
		if (!DrawList.replace(mode, type)) original.call(mode, count, type, offset);
	}
}
