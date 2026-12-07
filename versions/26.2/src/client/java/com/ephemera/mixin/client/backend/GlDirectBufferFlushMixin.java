package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.opengl.DirectStateAccess;
import com.mojang.blaze3d.opengl.GlBuffer;
import com.mojang.blaze3d.opengl.GlStateManager;
import java.nio.ByteBuffer;
import java.util.Locale;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.system.MemoryUtil;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * MC 26.2 OpenGL {@code GlBuffer$Direct} allocation-free unmap &amp; read-only flush skip: vanilla's
 * {@code Direct$1.run()} calls {@code flushMappedBufferRange(handle(), slice().offset(),
 * slice().length(), usage())}, allocating two {@code GpuBufferSlice}s per unmap and flushing even
 * on read-only maps. Flushes the full buffer {@code (0L, this.size())} (avoiding AMD OpenGL
 * partial-range flush stalls in {@code glClientWaitSync}/{@code submit()}) only on writable maps
 * while eliminating both {@code GpuBufferSlice} allocations in the unmap callback and preserving
 * one-shot close and {@code unmap()}.
 */
@Mixin(GlBuffer.Direct.class)
abstract class GlDirectBufferFlushMixin extends GlBuffer {
	@Unique private static final int EPHEMERA$GL_MAP_FLUSH_EXPLICIT_BIT = 16;
	@Unique private static int ephemera$amdVendorState; // 0 = unknown, 1 = AMD/ATI, -1 = other

	@Unique
	private static boolean ephemera$isAmdOpenGl() {
		int state = ephemera$amdVendorState;
		if (state != 0) {
			return state > 0;
		}
		String vendor = GL11C.glGetString(GL11C.GL_VENDOR);
		if (vendor == null) {
			return false;
		}
		String upper = vendor.toUpperCase(Locale.ROOT);
		boolean amd = upper.contains("AMD") || upper.contains("ATI");
		ephemera$amdVendorState = amd ? 1 : -1;
		return amd;
	}

	@Shadow @Final private DirectStateAccess dsa;
	@Shadow @Final protected int mappingFlags;
	@Shadow protected ByteBuffer mappedBuffer;
	@Shadow private void unmap() { throw new AssertionError(); }

	protected GlDirectBufferFlushMixin(int usage, long size, int handle, boolean canPersistentMap) {
		super(usage, size, handle, canPersistentMap);
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates two {@code GpuBufferSlice} allocations inside {@code Direct$1.run()} and
	 *         skips explicit buffer flushes on read-only maps, while keeping full-buffer
	 *         {@code (0L, size)} flushes on writable maps for AMD OpenGL driver stability.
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
		boolean optimizeFlush = EphemeraCommon.config().backendGlDispatchCache;
		long fullSize = this.size();
		// AMD OpenGL drivers can stall on partial-range flushes during glClientWaitSync/submit;
		// use full-range flush ONLY on single-caller AMD buffers and exact (offset, length)
		// flushes everywhere else (NVIDIA/Intel/Mesa or concurrently mapped buffers).
		// Note: persistently mapped GlBuffer.Direct holds 1 permanent mappingRefCount from <init>,
		// so a single active caller has mappingRefCount == 2 (non-persistent == 1).
		int singleCallerRefCount = (this.canPersistentMap
			&& (this.usage() & (GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_MAP_WRITE)) != 0) ? 2 : 1;
		boolean useFullRange = optimizeFlush && ephemera$isAmdOpenGl() && this.mappingRefCount <= singleCallerRefCount;
		long flushOffset = useFullRange ? 0L : offset;
		long flushLength = useFullRange ? fullSize : length;
		boolean shouldFlush = (this.mappingFlags & EPHEMERA$GL_MAP_FLUSH_EXPLICIT_BIT) != 0
			&& (!optimizeFlush || (write && flushLength > 0L));
		return new GpuBufferSlice.MappedView(
			this.slice(offset, length),
			MemoryUtil.memSlice(this.mappedBuffer, (int) offset, (int) length),
			new RangeUnmap(this, this.dsa, this.handle(), this.usage(), flushOffset, flushLength, shouldFlush)
		);
	}

	@Unique
	void ephemera$unmapDirect() {
		this.unmap();
	}

	private static final class RangeUnmap implements Runnable {
		private final GlDirectBufferFlushMixin owner;
		private final DirectStateAccess dsa;
		private final int handle;
		private final int usage;
		private final long offset;
		private final long length;
		private final boolean shouldFlush;
		private boolean closed;

		RangeUnmap(GlDirectBufferFlushMixin owner, DirectStateAccess dsa, int handle, int usage,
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
