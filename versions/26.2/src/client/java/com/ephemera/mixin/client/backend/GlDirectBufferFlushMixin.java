package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.render.GlVendor;
import com.ephemera.render.backend.GlCoherentWrites;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.opengl.DirectStateAccess;
import com.mojang.blaze3d.opengl.GlBuffer;
import com.mojang.blaze3d.opengl.GlConst;
import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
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
 * on read-only maps. Write-only persistent buffers use coherent storage by default. Explicit
 * mappings flush the written range for instance uploads and retain the AMD workaround for
 * ordinary single-writer maps.
 *
 * <p>Persistently mapped buffers keep their mapping for their whole lifetime, so render-thread maps
 * of block-aligned ranges (the {@code DynamicUniformStorage.writeUniform} pattern) reuse a cached
 * immutable {@code GpuBufferSlice} and a cached {@code ByteBuffer} view of the same bytes instead
 * of allocating both per map. A view slot is exclusively owned from {@code map} until its
 * {@code MappedView} closes; overlapping or nested maps of a busy slot fall back to fresh
 * allocations, and every reused view is reset to position 0, full limit and the mapping's order.
 */
@Mixin(GlBuffer.Direct.class)
abstract class GlDirectBufferFlushMixin extends GlBuffer implements com.ephemera.render.backend.GlWriteLease {
	@Unique private static final int EPHEMERA$GL_MAP_FLUSH_EXPLICIT_BIT = 16;
	@Unique private static final int EPHEMERA$MAX_CACHED_VIEWS = 2048;
	@Unique private static int ephemera$amdVendorState; // 0 = unknown, 1 = AMD/ATI, -1 = other
	@Unique private static volatile Thread ephemera$renderThread;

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
		boolean amd = GlVendor.isAmdOrAtiVendor(vendor);
		ephemera$amdVendorState = amd ? 1 : -1;
		return amd;
	}

	@Shadow @Final private DirectStateAccess dsa;
	@Shadow @Final protected int mappingFlags;
	@Shadow protected ByteBuffer mappedBuffer;
	@Unique private boolean ephemera$explicitFlush;
	@Unique private static boolean ephemera$reportMapping = System.getProperty("ephemera.bench.runId") != null;

	@Unique
	private int ephemera$effectiveFlags() {
		// If a compatibility override suppressed the storage mixin, mapping must stay explicit.
		return (GlConst.bufferUsageToGlFlag(this.usage()) & org.lwjgl.opengl.GL44C.GL_MAP_COHERENT_BIT) != 0
			? GlCoherentWrites.flags(this.mappingFlags) : this.mappingFlags;
	}

	@Shadow private void unmap() { throw new AssertionError(); }

	// Render-thread-only view cache indexed by offset / length; see class javadoc.
	@Unique private GpuBufferSlice.MappedView[] ephemera$leases;
	@Unique private int ephemera$activeLease = -1;
	@Unique private int ephemera$prefix;

	@Override
	public GpuBufferSlice.MappedView ephemera$writePrefix(long used, long capacity) {
		var view = ephemera$tryWrite(0, capacity);
		if (view != null) ephemera$prefix = (int) used;
		return view;
	}

	@Override
	public GpuBufferSlice.MappedView ephemera$tryWrite(long offset, long length) {
		if (!this.canPersistentMap || this.mappingRefCount != 1 || this.mappedBuffer == null
				|| (this.usage() & GpuBuffer.USAGE_MAP_WRITE) == 0 || this.isClosed()
				|| offset < 0 || length <= 0 || offset > Integer.MAX_VALUE || length > Integer.MAX_VALUE
				|| offset + length > this.size() || !EphemeraCommon.config().backendGlDispatchCache) return null;
		int slot = ephemera$acquireViewSlot(offset, length);
		if (slot < 0) return null;
		try {
			if (ephemera$leases == null) {
				ephemera$leases = new GpuBufferSlice.MappedView[ephemera$cachedViews.length];
			} else if (slot >= ephemera$leases.length) {
				ephemera$leases = Arrays.copyOf(ephemera$leases, ephemera$cachedViews.length);
			}
			var lease = ephemera$leases[slot];
			if (lease == null || lease.data() != ephemera$cachedViews[slot]) {
				lease = new GpuBufferSlice.MappedView(ephemera$cachedSlices[slot], ephemera$cachedViews[slot],
					this::ephemera$releaseWrite);
				ephemera$leases[slot] = lease;
			}
			ephemera$activeLease = slot;
			this.mappingRefCount++;
			return lease;
		} catch (Throwable failure) {
			ephemera$busyViews[slot] = false;
			throw failure;
		}
	}

	@Unique
	private void ephemera$releaseWrite() {
		int slot = ephemera$activeLease;
		if (slot < 0) return;
		ephemera$activeLease = -1;
		GpuBufferSlice range = ephemera$cachedSlices[slot];
		int prefix = ephemera$prefix;
		ephemera$prefix = 0;
		ephemera$finishView((int) range.offset(), prefix > 0 ? prefix : (int) range.length(), slot,
			ephemera$explicitFlush,
			prefix == 0 && this.mappingRefCount == 2 && ephemera$isAmdOpenGl());
	}

	@Unique private GpuBufferSlice[] ephemera$cachedSlices;
	@Unique private ByteBuffer[] ephemera$cachedViews;
	@Unique private boolean[] ephemera$busyViews;
	@Unique private ByteBuffer ephemera$cachedMapping;
	@Unique private ByteOrder ephemera$cachedOrder;
	@Unique private boolean ephemera$viewCacheDisabled;

	protected GlDirectBufferFlushMixin(int usage, long size, int handle, boolean canPersistentMap) {
		super(usage, size, handle, canPersistentMap);
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates two {@code GpuBufferSlice} allocations inside {@code Direct$1.run()} and
	 *         skips explicit buffer flushes on read-only maps, while keeping full-buffer
	 *         {@code (0L, size)} flushes on writable maps for AMD OpenGL driver stability. Reuses
	 *         cached slice and {@code ByteBuffer} views for persistently mapped buffers.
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
		if (this.mappedBuffer == null) {
			GlStateManager.clearGlErrors();
			int flags = ephemera$effectiveFlags();
			this.mappedBuffer = this.dsa.mapBufferRange(this.handle(), 0L, this.size(), flags, this.usage());
			if (this.mappedBuffer == null) {
				throw new IllegalStateException("Failed to map buffer");
			}
			ephemera$explicitFlush = (flags & EPHEMERA$GL_MAP_FLUSH_EXPLICIT_BIT) != 0;
			if (ephemera$reportMapping && this.canPersistentMap && write && !read) {
				ephemera$reportMapping = false;
				org.slf4j.LoggerFactory.getLogger("Ephemera/OpenGL").info("Persistent GL writes coherent={}, explicitFlush={}",
					(flags & org.lwjgl.opengl.GL44C.GL_MAP_COHERENT_BIT) != 0, ephemera$explicitFlush);
			}
		}
		boolean optimizeFlush = EphemeraCommon.config().backendGlDispatchCache;
		// Persistently mapped GlBuffer.Direct holds 1 permanent mappingRefCount from <init>, so a
		// single active caller has mappingRefCount == 2 (non-persistent == 1).
		boolean persistent = this.canPersistentMap
			&& (this.usage() & (GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_MAP_WRITE)) != 0;
		// Everything that can throw runs before mappingRefCount++, so a failed map never leaks a ref.
		// The permanent <init> map (refcount 0) is never closed, so it must not claim a view slot.
		int slot = optimizeFlush && persistent && this.mappingRefCount > 0
			? ephemera$acquireViewSlot(offset, length) : -1;
		GpuBufferSlice slice;
		ByteBuffer data;
		if (slot >= 0) {
			slice = this.ephemera$cachedSlices[slot];
			data = this.ephemera$cachedViews[slot];
		} else {
			slice = this.slice(offset, length);
			data = MemoryUtil.memSlice(this.mappedBuffer, (int) offset, (int) length);
		}
		this.mappingRefCount++;
		// AMD OpenGL drivers can stall on partial-range flushes during glClientWaitSync/submit;
		// use full-range flush ONLY on single-caller AMD buffers and exact (offset, length)
		// flushes everywhere else (NVIDIA/Intel/Mesa or concurrently mapped buffers).
		int singleCallerRefCount = persistent ? 2 : 1;
		boolean useFullRange = optimizeFlush && persistent && ephemera$isAmdOpenGl() && this.mappingRefCount <= singleCallerRefCount;
		long flushLength = useFullRange ? this.size() : length;
		boolean shouldFlush = ephemera$explicitFlush
			&& (!optimizeFlush || (write && flushLength > 0L));
		return new GpuBufferSlice.MappedView(
			slice, data, new RangeUnmap(this, (int) offset, (int) length, slot, shouldFlush, useFullRange)
		);
	}

	/**
	 * Claims the cached view slot for {@code [offset, offset + length)}, populating it on first
	 * use, or returns -1 when the range is not cacheable or its slot is still owned by an open view.
	 *
	 * <p>Runs on every uniform map, so it checks the render thread with a cached {@code Thread}
	 * identity first (same latch pattern as {@code ParticleCullingManager}) and replaces the two
	 * 64-bit divisions for power-of-two lengths — every {@code DynamicUniformStorage} 256-byte
	 * UBO block — with a shift and a mask test.
	 */
	@Unique
	int ephemera$acquireViewSlot(long offset, long length) {
		if (this.ephemera$viewCacheDisabled || length <= 0L) {
			return -1;
		}
		Thread cur = Thread.currentThread();
		if (cur != ephemera$renderThread) {
			if (ephemera$renderThread != null || !RenderSystem.isOnRenderThread()) {
				return -1;
			}
			ephemera$renderThread = cur;
		}
		long index;
		if ((length & (length - 1L)) == 0L) {
			if ((offset & (length - 1L)) != 0L) {
				return -1;
			}
			index = offset >>> Long.numberOfTrailingZeros(length);
		} else {
			if (offset % length != 0L) {
				return -1;
			}
			index = offset / length;
		}
		if (index >= EPHEMERA$MAX_CACHED_VIEWS) {
			return -1;
		}
		ByteBuffer mapping = this.mappedBuffer;
		if (this.ephemera$cachedMapping != mapping) {
			if (this.ephemera$cachedMapping != null) {
				// A persistent mapping never moves; if it somehow did, stop caching rather than
				// risk handing out views of stale memory.
				this.ephemera$viewCacheDisabled = true;
				this.ephemera$cachedSlices = null;
				this.ephemera$cachedViews = null;
				this.ephemera$busyViews = null;
				this.ephemera$cachedMapping = null;
				return -1;
			}
			this.ephemera$cachedMapping = mapping;
		}
		int slot = (int) index;
		ephemera$ensureViewCapacity(slot + 1);
		if (this.ephemera$busyViews[slot]) {
			return -1;
		}
		GpuBufferSlice slice = this.ephemera$cachedSlices[slot];
		if (slice == null || slice.length() != length) {
			this.ephemera$cachedSlices[slot] = this.slice(offset, length);
		}
		ByteBuffer view = this.ephemera$cachedViews[slot];
		if (view == null || view.capacity() != (int) length) {
			view = MemoryUtil.memSlice(mapping, (int) offset, (int) length);
			if (this.ephemera$cachedOrder == null) {
				this.ephemera$cachedOrder = view.order();
			}
			this.ephemera$cachedViews[slot] = view;
		}
		view.clear();
		view.order(this.ephemera$cachedOrder);
		this.ephemera$busyViews[slot] = true;
		return slot;
	}

	@Unique
	private void ephemera$ensureViewCapacity(int required) {
		boolean[] busy = this.ephemera$busyViews;
		if (busy != null && busy.length >= required) {
			return;
		}
		int capacity = busy == null ? 16 : busy.length;
		while (capacity < required) {
			capacity <<= 1;
		}
		capacity = Math.min(capacity, EPHEMERA$MAX_CACHED_VIEWS);
		if (busy == null) {
			this.ephemera$cachedSlices = new GpuBufferSlice[capacity];
			this.ephemera$cachedViews = new ByteBuffer[capacity];
			this.ephemera$busyViews = new boolean[capacity];
		} else {
			this.ephemera$cachedSlices = Arrays.copyOf(this.ephemera$cachedSlices, capacity);
			this.ephemera$cachedViews = Arrays.copyOf(this.ephemera$cachedViews, capacity);
			this.ephemera$busyViews = Arrays.copyOf(busy, capacity);
		}
	}

	@Unique
	void ephemera$finishView(int offset, int length, int slot, boolean shouldFlush, boolean fullRange) {
		try {
			if (shouldFlush) {
				if (fullRange) {
					this.dsa.flushMappedBufferRange(this.handle(), 0L, this.size(), this.usage());
				} else {
					this.dsa.flushMappedBufferRange(this.handle(), offset, length, this.usage());
				}
			}
		} finally {
			boolean[] busy = this.ephemera$busyViews;
			if (slot >= 0 && busy != null && slot < busy.length) {
				busy[slot] = false;
			}
			this.unmap();
		}
	}

	/**
	 * One-shot per-view close callback. One is still allocated per map, so the flush range is
	 * packed into ints (map() rejects ranges past 2 GB) and buffer state is read from the owner.
	 */
	private static final class RangeUnmap implements Runnable {
		private final GlDirectBufferFlushMixin owner;
		private final int offset;
		private final int length;
		private final int slot;
		private final boolean shouldFlush;
		private final boolean fullRange;
		private boolean closed;

		RangeUnmap(GlDirectBufferFlushMixin owner, int offset, int length, int slot,
				boolean shouldFlush, boolean fullRange) {
			this.owner = owner;
			this.offset = offset;
			this.length = length;
			this.slot = slot;
			this.shouldFlush = shouldFlush;
			this.fullRange = fullRange;
		}

		@Override
		public void run() {
			if (closed) {
				return;
			}
			closed = true;
			owner.ephemera$finishView(offset, length, slot, shouldFlush, fullRange);
		}
	}
}
