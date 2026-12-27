package com.ephemera.mixin.client.backend;

import org.lwjgl.opengl.GL33C;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * A driver can refuse an upload map. Preserve the scratch-copy fallback even when Sodium
 * owns buffer retirement. Release an abandoned scratch area before a mod can cancel close.
 */
@Mixin(targets = "com.mojang.blaze3d.opengl.GlTransientMemory" + "$Fallback", priority = 1100)
abstract class GlFallbackMappingMixin {
	@Unique private static boolean ephemera$mapFailureLogged;

	/** Stand-in for a refused map; only set between the paired map and unmap calls. */
	@Unique private long ephemera$scratch;
	@Unique private long ephemera$scratchOffset;
	@Unique private long ephemera$scratchLength;

	@Inject(method = "close", at = @At("HEAD"))
	private void ephemera$releaseScratch(CallbackInfo ci) {
		if (ephemera$scratch != 0L) {
			MemoryUtil.nmemFree(ephemera$scratch);
			ephemera$scratch = 0L;
		}
	}

	@Redirect(method = {"uploadGpu", "multiUploadGpu"}, at = @At(value = "INVOKE",
		target = "Lorg/lwjgl/opengl/GL33C;nglMapBufferRange(IJJI)J"))
	private long ephemera$mapOrScratch(int target, long offset, long length, int access) {
		// Left over only if a previous copy threw before its unmap.
		MemoryUtil.nmemFree(ephemera$scratch);
		ephemera$scratch = 0L;
		long mapped = GL33C.nglMapBufferRange(target, offset, length, access);
		if (mapped != 0L || length <= 0L) {
			return mapped;
		}
		if (!ephemera$mapFailureLogged) {
			ephemera$mapFailureLogged = true;
			LoggerFactory.getLogger("Ephemera").warn(
				"The graphics driver refused to map an upload buffer ({} bytes, GL error {}); copying instead", length, GL33C.glGetError());
		}
		ephemera$scratchOffset = offset;
		ephemera$scratchLength = length;
		return ephemera$scratch = MemoryUtil.nmemAllocChecked(length);
	}

	@Redirect(method = {"uploadGpu", "multiUploadGpu"}, at = @At(value = "INVOKE",
		target = "Lorg/lwjgl/opengl/GL33C;glUnmapBuffer(I)Z"))
	private boolean ephemera$unmapOrUpload(int target) {
		long scratch = ephemera$scratch;
		if (scratch == 0L) {
			return GL33C.glUnmapBuffer(target);
		}
		ephemera$scratch = 0L;
		GL33C.nglBufferSubData(target, ephemera$scratchOffset, ephemera$scratchLength, scratch);
		MemoryUtil.nmemFree(scratch);
		return true;
	}
}
