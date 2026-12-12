package com.ephemera.mixin.client.backend;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.common.BaseGpuBuffer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Caches the immutable whole-buffer {@link GpuBufferSlice} {@code (this, 0, size)} on
 * {@link BaseGpuBuffer} (inherited by both {@code GlBuffer$Direct} and
 * {@code VulkanGpuBuffer$Direct}; transient GPU buffers override {@code slice()} themselves).
 * Eliminates ~19 MB / 8 s of per-draw {@code GpuBufferSlice} allocations across both Vulkan
 * and OpenGL backends on MC 26.3.
 */
@Mixin(BaseGpuBuffer.class)
abstract class BaseGpuBufferSliceMixin implements GpuBuffer {
	@Shadow @Final private long size;

	@Unique private GpuBufferSlice ephemera$wholeSlice;

	@Override
	public GpuBufferSlice slice() {
		GpuBufferSlice cached = this.ephemera$wholeSlice;
		if (cached == null) {
			cached = new GpuBufferSlice(this, 0L, this.size);
			this.ephemera$wholeSlice = cached;
		}
		return cached;
	}

	@Override
	public GpuBufferSlice slice(long offset, long length) {
		if (offset == 0L && length == this.size && length >= 0L) {
			return this.slice();
		}
		return GpuBuffer.super.slice(offset, length);
	}
}
