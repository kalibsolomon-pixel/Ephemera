package com.ephemera.mixin.client.backend;

import com.ephemera.core.render.RetireRing;
import com.mojang.blaze3d.util.TransientBlockAllocator;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Per-frame uploads on GPUs without persistent mapping.
 *
 * <p>Vanilla fills recycled buffers through unsynchronized maps but hands them back in the same
 * submit that used them, so the GPU may still be reading; hold them until it is done. Vanilla also
 * copies through the mapped pointer unchecked, so a driver that refuses the map takes the whole
 * process down; upload from ordinary memory instead.
 */
// Split so the version rename of the outer class also reaches the nested class name.
@Mixin(targets = "com.mojang.blaze3d.opengl.GlTransientMemory" + "$Fallback")
abstract class GlFallbackTransientMemoryMixin {
	@Unique private static boolean ephemera$mapFailureLogged;

	@Shadow @Final private TransientBlockAllocator<?> blockAllocator;
	@Unique private final RetireRing ephemera$inFlight = new RetireRing();
	/** Stand-in for a refused map; only set between the paired map and unmap calls. */
	@Unique private long ephemera$scratch;
	@Unique private long ephemera$scratchOffset;
	@Unique private long ephemera$scratchLength;

	@Redirect(method = "rotate", at = @At(value = "INVOKE", target = "Ljava/lang/Runnable;run()V"))
	private void ephemera$retireWhenGpuIsDone(Runnable retire) {
		ephemera$inFlight.push(retire);
	}

	@Inject(method = "close", at = @At("TAIL"))
	private void ephemera$releaseOnClose(CallbackInfo ci) {
		if (ephemera$scratch != 0L) {
			MemoryUtil.nmemFree(ephemera$scratch);
			ephemera$scratch = 0L;
		}
		ephemera$inFlight.drain();
		blockAllocator.close();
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
