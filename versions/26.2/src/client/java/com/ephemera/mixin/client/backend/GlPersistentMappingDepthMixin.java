package com.ephemera.mixin.client.backend;

import com.ephemera.core.render.SubmitDepth;
import com.ephemera.render.backend.GlRingDepth;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Gives the persistent transient-memory mapping one rotation per submit in flight. Blocks retire
 * when their slot comes round again, so with three submits in flight two slots would hand a
 * block back while the GPU still reads it.
 */
// Split so the version rename of the outer class also reaches the nested class name.
@Mixin(targets = "com.mojang.blaze3d.opengl.GlTransientMemory" + "$PersistentMapping")
abstract class GlPersistentMappingDepthMixin {
	@Inject(method = "<clinit>", at = @At("RETURN"))
	private static void ephemera$markExpanded(CallbackInfo ci) {
		GlRingDepth.markRotationsExpanded();
	}

	@ModifyConstant(method = "<init>", constant = @Constant(intValue = 2, ordinal = 0))
	private int ephemera$rotationSlots(int vanillaSlots) {
		return SubmitDepth.MAX;
	}
}
