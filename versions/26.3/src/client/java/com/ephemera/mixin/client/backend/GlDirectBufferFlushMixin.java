package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.backend.MappedViewSlotIndex;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.opengl.DirectStateAccess;
import com.mojang.renderpearl.backend.opengl.GlBuffer;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.lwjgl.system.MemoryUtil;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * MC 26.3 OpenGL {@code GlBuffer$Direct} allocation-free persistent-map reuse: vanilla's
 * {@code map(offset, length, read, write)} allocates a fresh {@code GpuBufferSlice} (183 MB/10s
 * in the wave8 OpenGL profile) and a fresh {@code MemoryUtil.memSlice} view (99.8 MB/10s of
 * {@code DirectByteBuffer}) on every call, even though persistently mapped buffers keep their
 * mapping for their whole lifetime. Render-thread maps of block-aligned ranges (the
 * {@code DynamicUniformStorage} uniform-write pattern) reuse a cached immutable
 * {@code GpuBufferSlice} and a cached {@code ByteBuffer} view of the same bytes instead. A view
 * slot is exclusively owned from {@code map} until its {@code MappedView} closes; overlapping or
 * nested maps of a busy slot fall back to fresh allocations, and every reused view is reset to
 * position 0, full limit and the mapping's order.
 *
 * <p>Unlike MC 26.2 this version never flushes (no {@code glFlushMappedBufferRange} call exists
 * in the 26.3 map/unmap path), so the vendor-specific flush handling of the 26.2 mixin is gone;
 * everything else follows the proven Wave 5B + 6B design. Validation order, exception messages,
 * and the {@code mappingRefCount} increment before the initial {@code glMapBufferRange} match
 * the 26.3 bytecode exactly.
 */
@Mixin(GlBuffer.Direct.class)
abstract class GlDirectBufferFlushMixin extends GlBuffer implements com.ephemera.render.backend.GlWriteLease {
	@Unique private static final int EPHEMERA$MAX_CACHED_VIEWS = MappedViewSlotIndex.MAX_SLOTS;

	@Shadow @Final private DirectStateAccess dsa;
	@Shadow @Final protected int mappingFlags;
	@Shadow protected ByteBuffer mappedBuffer;

	/**
	 * Vanilla's private one-shot unmap. The stub body mirrors vanilla byte for byte so unit tests
	 * can run the full map/close cycle; Mixin discards it when the real method is present at
	 * apply time.
	 */
	@Shadow
	private void unmap() {
		if (--this.mappingRefCount == 0) {
			this.dsa.unmapBuffer(this.handle(), this.usage());
			this.mappedBuffer = null;
		}
	}

	// Render-thread-only view cache indexed by offset / length; see class javadoc.
	@Unique private static volatile Thread ephemera$renderThread;
	@Unique private GpuBufferSlice.MappedView[] ephemera$leases;
	@Unique private int ephemera$activeLease = -1;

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
		ephemera$finishView(slot);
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
	 * @reason Reuses the cached slice and {@code ByteBuffer} view for block-aligned render-thread
	 *         maps of persistently mapped buffers, eliminating the per-map
	 *         {@code GpuBufferSlice} + {@code DirectByteBuffer} allocations. All seven vanilla
	 *         preconditions run first in vanilla's order with vanilla's messages, and the
	 *         {@code mappingRefCount} increment still precedes the initial
	 *         {@code glMapBufferRange} exactly as in vanilla.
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
		int refBefore = this.mappingRefCount;
		this.mappingRefCount = refBefore + 1;
		if (this.mappedBuffer == null) {
			GlStateManager.clearGlErrors();
			this.mappedBuffer = this.dsa.mapBufferRange(this.handle(), 0L, this.size(), this.mappingFlags, this.usage());
			if (this.mappedBuffer == null) {
				throw new IllegalStateException("Failed to map buffer");
			}
		}
		// Persistently mapped GlBuffer.Direct maps (0, size) once in <init>, so its refcount is
		// always >= 1; a single active caller sits at refBefore == 1 (non-persistent == 0).
		boolean persistent = this.canPersistentMap
			&& (this.usage() & (GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_MAP_WRITE)) != 0;
		// Slot acquisition runs after the initial map can no longer fail, so a failed map never
		// leaks a busy view slot; refBefore keeps the pre-increment vanilla observation.
		int slot = EphemeraCommon.config().backendGlDispatchCache && persistent && refBefore > 0
			? this.ephemera$acquireViewSlot(offset, length) : -1;
		GpuBufferSlice slice;
		ByteBuffer data;
		if (slot >= 0) {
			slice = this.ephemera$cachedSlices[slot];
			data = this.ephemera$cachedViews[slot];
		} else {
			slice = this.slice(offset, length);
			data = MemoryUtil.memSlice(this.mappedBuffer, (int) offset, (int) length);
		}
		return new GpuBufferSlice.MappedView(slice, data, new RangeUnmap(this, slot));
	}

	/**
	 * Claims the cached view slot for {@code [offset, offset + length)}, populating it on first
	 * use, or returns -1 when the range is not cacheable or its slot is still owned by an open
	 * view.
	 *
	 * <p>Runs on every uniform map, so it checks the render thread with a cached {@code Thread}
	 * identity first (same latch pattern as the 26.2 mixin) and takes the block-aligned index
	 * from {@link MappedViewSlotIndex}.
	 */
	@Unique
	int ephemera$acquireViewSlot(long offset, long length) {
		if (this.ephemera$viewCacheDisabled) {
			return -1;
		}
		int slot = MappedViewSlotIndex.index(offset, length);
		if (slot < 0) {
			return -1;
		}
		Thread cur = Thread.currentThread();
		if (cur != ephemera$renderThread) {
			if (ephemera$renderThread != null || !RenderSystem.isOnRenderThread()) {
				return -1;
			}
			ephemera$renderThread = cur;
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
	void ephemera$finishView(int slot) {
		boolean[] busy = this.ephemera$busyViews;
		if (slot >= 0 && busy != null && slot < busy.length) {
			busy[slot] = false;
		}
		this.unmap();
	}

	/**
	 * One-shot per-view close callback (vanilla's {@code Direct$1} cannot be instantiated from
	 * another package). It only releases the view slot and runs vanilla's unmap; 26.3 has no
	 * explicit flush step.
	 */
	private static final class RangeUnmap implements Runnable {
		private final GlDirectBufferFlushMixin owner;
		private final int slot;
		private boolean closed;

		RangeUnmap(GlDirectBufferFlushMixin owner, int slot) {
			this.owner = owner;
			this.slot = slot;
		}

		@Override
		public void run() {
			if (closed) {
				return;
			}
			closed = true;
			owner.ephemera$finishView(slot);
		}
	}
}
