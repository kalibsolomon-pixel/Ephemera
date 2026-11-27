package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.opengl.DirectStateAccess;
import com.mojang.blaze3d.opengl.GlBuffer;
import com.mojang.blaze3d.opengl.GlStateManager;
import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryUtil;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * MC 26.2 OpenGL {@code GlBuffer$Direct} exact-range flush: vanilla's {@code Direct$1.run()}
 * calls {@code flushMappedBufferRange(handle(), slice().offset(), slice().length(), usage())},
 * allocating two {@code GpuBufferSlice}s and flushing the entire buffer (256 KiB–4 MiB) even for
 * tiny writes or read-only maps. Flushes only the actually mapped writable {@code (offset, length)}
 * range and preserves one-shot close and {@code unmap()}.
 */
@Mixin(GlBuffer.Direct.class)
abstract class GlDirectBufferFlushMixin extends GlBuffer {
	@Unique private static final int EPHEMERA$GL_MAP_FLUSH_EXPLICIT_BIT = 16;

	@Shadow @Final private DirectStateAccess dsa;
	@Shadow @Final protected int mappingFlags;
	@Shadow protected ByteBuffer mappedBuffer;
	@Shadow private void unmap() { throw new AssertionError(); }

	protected GlDirectBufferFlushMixin(int usage, long size, int handle, boolean canPersistentMap) {
		super(usage, size, handle, canPersistentMap);
	}

	/**
	 * @author Ephemera
	 * @reason Flushes only the mapped writable {@code (offset, length)} range instead of the full
	 *         buffer and eliminates two {@code GpuBufferSlice} allocations inside {@code Direct$1.run()}.
	 */
	@Overwrite
	public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
		if (this.isClosed()) {
			throw new IllegalStateException("Buffer already closed");
		}
		if (!read && !write) {
			throw new IllegalArgumentException("At least read or write must be true");
		}
		if (read && (this.usage() & GpuBuffer.USAGE_MAP_READ) == 0) {
			throw new IllegalStateException("Buffer is not readable");
		}
		if (write && (this.usage() & GpuBuffer.USAGE_MAP_WRITE) == 0) {
			throw new IllegalStateException("Buffer is not writable");
		}
		if (offset + length > this.size()) {
			throw new IllegalArgumentException("Cannot map more data than this buffer can hold (attempting to map "
				+ length + " bytes at offset " + offset + " from " + this.size() + " size buffer)");
		}
		if (offset > Integer.MAX_VALUE || length > Integer.MAX_VALUE) {
			throw new IllegalArgumentException("Mapping buffers larger than 2GB is not supported");
		}
		if (offset < 0L || length < 0L) {
			throw new IllegalArgumentException("Offset or length must be positive integer values");
		}
		this.mappingRefCount++;
		if (this.mappedBuffer == null) {
			GlStateManager.clearGlErrors();
			this.mappedBuffer = this.dsa.mapBufferRange(this.handle(), 0L, this.size(), this.mappingFlags, this.usage());
			if (this.mappedBuffer == null) {
				throw new IllegalStateException("Failed to map buffer");
			}
		}
		boolean exactFlush = EphemeraCommon.config().backendGlDispatchCache;
		long flushOffset = exactFlush ? offset : 0L;
		long flushLength = exactFlush ? length : this.size();
		boolean shouldFlush = (this.mappingFlags & EPHEMERA$GL_MAP_FLUSH_EXPLICIT_BIT) != 0
			&& (!exactFlush || (write && flushLength > 0L));
		return new GpuBufferSlice.MappedView(
			this.slice(offset, length),
			MemoryUtil.memSlice(this.mappedBuffer, (int) offset, (int) length),
			new ExactRangeUnmap(this, this.dsa, this.handle(), this.usage(), flushOffset, flushLength, shouldFlush)
		);
	}

	@Unique
	void ephemera$unmapDirect() {
		this.unmap();
	}

	private static final class ExactRangeUnmap implements Runnable {
		private final GlDirectBufferFlushMixin owner;
		private final DirectStateAccess dsa;
		private final int handle;
		private final int usage;
		private final long offset;
		private final long length;
		private final boolean shouldFlush;
		private boolean closed;

		ExactRangeUnmap(GlDirectBufferFlushMixin owner, DirectStateAccess dsa, int handle, int usage,
				long offset, long length, boolean shouldFlush) {
			this.owner = owner;
			this.dsa = dsa;
			this.handle = handle;
			this.usage = usage;
			this.offset = offset;
			this.length = length;
			this.shouldFlush = shouldFlush;
		}

		@Override
		public void run() {
			if (closed) {
				return;
			}
			closed = true;
			try {
				if (shouldFlush) {
					dsa.flushMappedBufferRange(handle, offset, length, usage);
				}
			} finally {
				owner.ephemera$unmapDirect();
			}
		}
	}
}
