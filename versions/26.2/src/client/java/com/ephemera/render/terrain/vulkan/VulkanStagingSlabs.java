package com.ephemera.render.terrain.vulkan;

import com.ephemera.core.render.StagingSlabs;
import org.jspecify.annotations.Nullable;

/**
 * Mapped staging memory for mesh-arena uploads. Slabs are reused once the submit that copied
 * out of them has completed, so the arena no longer assumes a fixed number of frames in flight,
 * and a burst adds slabs instead of doubling one buffer and shrinking it again later.
 */
final class VulkanStagingSlabs {
	static final long SLAB_BYTES = 8L << 20;
	static final int MIN_SLABS = 2;
	static final int MAX_SLABS = 32;

	interface Backing {
		VulkanMeshArena.GpuBuf create(long bytes);

		/** Destroys the buffer once the GPU is done with everything recorded so far. */
		void destroyLater(VulkanMeshArena.GpuBuf buffer);
	}

	private final Backing backing;
	private final StagingSlabs slabs = new StagingSlabs(SLAB_BYTES, MIN_SLABS, MAX_SLABS);
	private final VulkanMeshArena.GpuBuf[] buffers = new VulkanMeshArena.GpuBuf[MAX_SLABS];
	// A request larger than a slab gets its own buffer, destroyed once its copy has run.
	private VulkanMeshArena.@Nullable GpuBuf oversize;

	VulkanStagingSlabs(Backing backing) {
		this.backing = backing;
		try {
			for (int i = 0; i < MIN_SLABS; i++) {
				buffers[i] = backing.create(SLAB_BYTES);
			}
		} catch (Throwable t) {
			for (int i = 0; i < MIN_SLABS; i++) {
				if (buffers[i] != null) {
					backing.destroyLater(buffers[i]);
					buffers[i] = null;
				}
			}
			throw t;
		}
	}

	/**
	 * Reserves {@code bytes} (16-byte aligned) for copies recorded into {@code submit}.
	 * Returns a global offset, or {@link StagingSlabs#INVALID} when every slab is still in flight.
	 */
	long reserve(long bytes, long submit, long completed) {
		if (bytes > SLAB_BYTES) {
			if (oversize != null) {
				backing.destroyLater(oversize);
			}
			oversize = backing.create(bytes);
			return Long.MAX_VALUE;
		}
		long offset = slabs.allocate(bytes, 16L, submit, completed, false);
		if (offset != StagingSlabs.INVALID) {
			int slab = slabs.slabOf(offset);
			if (buffers[slab] == null) {
				buffers[slab] = backing.create(SLAB_BYTES);
			}
		}
		return offset;
	}

	VulkanMeshArena.GpuBuf buffer(long offset) {
		return offset == Long.MAX_VALUE ? oversize : buffers[slabs.slabOf(offset)];
	}

	long localOffset(long offset) {
		return offset == Long.MAX_VALUE ? 0L : slabs.localOffset(offset);
	}

	/** A copy out of {@code offset} was recorded into {@code submit}. */
	void recorded(long offset, long submit) {
		if (offset == Long.MAX_VALUE) {
			if (oversize != null) {
				backing.destroyLater(oversize);
				oversize = null;
			}
		} else {
			slabs.touch(offset, submit);
		}
	}

	/** Frees idle slabs above the minimum; call at an idle interval. */
	void trim(long completed) {
		int count = slabs.trimIdle(completed);
		for (int i = count; i < MAX_SLABS; i++) {
			if (buffers[i] != null) {
				backing.destroyLater(buffers[i]);
				buffers[i] = null;
			}
		}
	}

	int slabCount() {
		return slabs.slabCount();
	}

	/** Every buffer, including ones still in flight; for the arena's final destruction. */
	void forEachBuffer(java.util.function.Consumer<VulkanMeshArena.GpuBuf> action) {
		for (VulkanMeshArena.GpuBuf b : buffers) {
			if (b != null) {
				action.accept(b);
			}
		}
		if (oversize != null) {
			action.accept(oversize);
		}
	}
}
