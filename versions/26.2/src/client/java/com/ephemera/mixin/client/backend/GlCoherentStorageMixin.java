package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.GlCoherentWrites;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.blaze3d.opengl.GlConst;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Shared by both immutable storage overloads and both direct and emulated state access. */
@Mixin(GlConst.class)
abstract class GlCoherentStorageMixin {
	@ModifyReturnValue(method = "bufferUsageToGlFlag", at = @At("RETURN"))
	private static int ephemera$coherentStorage(int flags) {
		return GlCoherentWrites.flags(flags);
	}
}
