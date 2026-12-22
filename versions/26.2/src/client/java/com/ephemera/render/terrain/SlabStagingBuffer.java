package com.ephemera.render.terrain;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.memory.MemoryPressurePolicy;
import com.ephemera.core.render.StagingSlabs;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.buffers.GpuFence;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.vertex.StagingBuffer;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/**
 * Chunk staging split into 16 MiB persistently mapped slabs that recycle independently.
 *
 * <p>Vanilla stages into one buffer and only rotates it once every handle in it has been closed,
 * so a single allocation deferred across frames holds back the whole buffer. Here each slab tracks
 * its own open handles and the newest upload frame that copied out of it, and is reused once those
 * handles are closed and that frame's fence has signalled. Global offsets
 * ({@code slab * SLAB_BYTES + offsetInSlab}) keep vanilla's {@code BufferHandle} unchanged.
 *
 * <p>Copies record straight from the slab, so the staged bytes are written once instead of being
 * copied again into transient memory by {@code writeToBuffer}.
 */
public final class SlabStagingBuffer extends StagingBuffer {
	public static final int SLAB_BYTES = 16 << 20;
	static final int MIN_SLABS = 4;
	static final int MAX_SLABS = 16;
	private static final long ALIGN = 16L;
	private static final long TRIM_INTERVAL_NS = 30_000_000_000L;
	private static final ByteBuffer NO_WRITE_BUFFER = ByteBuffer.allocateDirect(0);

	private final String name;
	private final GpuDevice device;
	private final StagingSlabs slabs = new StagingSlabs(SLAB_BYTES, MIN_SLABS, MAX_SLABS);
	private final GpuBuffer[] buffers = new GpuBuffer[MAX_SLABS];
	private final GpuBufferSlice.MappedView[] views = new GpuBufferSlice.MappedView[MAX_SLABS];
	private final long[] addresses = new long[MAX_SLABS];
	private final long[] liveBytes = new long[MAX_SLABS];
	// Upload frames stand in for submits: copies made in frame f are done once f's fence signals.
	private final LongArrayFIFOQueue fenceFrames = new LongArrayFIFOQueue();
	private final ArrayDeque<GpuFence> fences = new ArrayDeque<>();
	private volatile long frame = 1;
	private volatile long completedFrame;
	private boolean copiedThisFrame;
	private volatile boolean growthWanted;
	private int backed;
	private long liveTotal;
	private long lastTrimNs = System.nanoTime();
	private boolean closed;

	public SlabStagingBuffer(String name, GpuDevice device) {
		this.name = name;
		this.device = device;
		try {
			for (int i = 0; i < MIN_SLABS; i++) {
				back(i);
			}
		} catch (Throwable t) {
			close();
			throw t;
		}
		slabs.setGrowthLimit(backed);
	}

	/** Vanilla's choice for {@code create}, or slabs when the device maps buffers persistently on Vulkan. */
	public static StagingBuffer create(String name, GpuDevice device, int size) {
		if (EphemeraCommon.config().terrainSlabStaging && "Vulkan".equals(device.getDeviceInfo().backendName())
			&& device.getDeviceInfo().features().persistentMapping()) {
			try {
				return new SlabStagingBuffer(name, device);
			} catch (RuntimeException e) {
				EphemeraCommon.LOGGER.warn("Slab chunk staging unavailable, using vanilla staging", e);
			}
		}
		return StagingBuffer.create(name, device, size);
	}

	private void back(int slab) {
		GpuBuffer buffer = device.createBuffer(() -> name + " slab " + slab,
			GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_SRC, SLAB_BYTES);
		GpuBufferSlice.MappedView view;
		try {
			view = buffer.map(false, true);
		} catch (Throwable t) {
			buffer.close();
			throw t;
		}
		buffers[slab] = buffer;
		views[slab] = view;
		addresses[slab] = MemoryUtil.memAddress(view.data());
		backed = Math.max(backed, slab + 1);
	}

	@Override
	public synchronized StagingBuffer.@Nullable BufferHandle tryAppend(ByteBuffer data) {
		int size = data.remaining();
		if (size > SLAB_BYTES) {
			throw new IllegalArgumentException("Cannot stage " + size + " bytes in " + SLAB_BYTES + "-byte slabs");
		}
		if (closed) {
			return null;
		}
		long offset = slabs.allocate(Math.max(size, 1), ALIGN, frame, completedFrame, true);
		if (offset == StagingSlabs.INVALID) {
			if (backed < MAX_SLABS) {
				growthWanted = true;
			}
			return null;
		}
		int slab = slabs.slabOf(offset);
		MemoryUtil.memCopy(MemoryUtil.memAddress(data), addresses[slab] + slabs.localOffset(offset), size);
		liveBytes[slab] += size;
		liveTotal += size;
		return new BufferHandle((int) offset, size);
	}

	/** {@code BufferHandle.close}, once per handle. */
	public synchronized void release(int offset, int size) {
		int slab = slabs.slabOf(offset);
		slabs.release(offset);
		liveBytes[slab] -= size;
		liveTotal -= size;
	}

	@Override
	protected ByteBuffer getWriteBuffer() {
		return NO_WRITE_BUFFER;
	}

	@Override
	protected void copyTo(CommandEncoder encoder, GpuBuffer dst, long dstOffset, long offset, long size) {
		int slab;
		long local;
		synchronized (this) {
			slab = slabs.slabOf(offset);
			local = slabs.localOffset(offset);
			slabs.touch(offset, frame);
			copiedThisFrame = true;
		}
		encoder.copyToBuffer(buffers[slab].slice(local, size), dst.slice(dstOffset, size));
	}

	@Override
	protected void rotateBuffer() {
		// Slabs recycle on their own.
	}

	/**
	 * Render thread, once per terrain upload pass: fences the previous frame's copies, retires
	 * frames whose fences signalled, adds a slab a worker ran out of room for, and trims idle slabs.
	 */
	public void frameTick(CommandEncoder encoder) {
		if (closed) {
			return;
		}
		long current = frame;
		if (copiedThisFrame) {
			fences.add(encoder.createFence());
			fenceFrames.enqueue(current);
			copiedThisFrame = false;
		}
		while (!fences.isEmpty() && fences.peek().awaitCompletion(0L)) {
			fences.poll().close();
			completedFrame = fenceFrames.dequeueLong();
		}
		if (fences.isEmpty()) {
			// Nothing in flight copies out of any slab.
			completedFrame = current;
		}
		frame = current + 1;
		synchronized (this) {
			if (growthWanted && backed < MAX_SLABS) {
				growthWanted = false;
				back(backed);
				slabs.setGrowthLimit(backed);
			}
			long now = System.nanoTime();
			if (EphemeraCommon.config().memoryTrimNativeBuffers && now - lastTrimNs >= TRIM_INTERVAL_NS) {
				lastTrimNs = now;
				int count = slabs.trimIdle(completedFrame);
				for (int i = backed - 1; i >= count; i--) {
					views[i].close();
					buffers[i].close();
					views[i] = null;
					buffers[i] = null;
					addresses[i] = 0L;
					MemoryPressurePolicy.recordNativeReclaimed(SLAB_BYTES);
				}
				backed = Math.min(backed, count);
				slabs.setGrowthLimit(backed);
			}
		}
	}

	/** Bytes held by open handles, for the upload pacer's fill ratio. */
	public synchronized long liveBytes() {
		return liveTotal;
	}

	public long capacityBytes() {
		return (long) SLAB_BYTES * MAX_SLABS;
	}

	@Override
	public synchronized void close() {
		if (closed) {
			return;
		}
		closed = true;
		for (GpuFence fence : fences) {
			fence.close();
		}
		fences.clear();
		fenceFrames.clear();
		for (int i = 0; i < MAX_SLABS; i++) {
			if (views[i] != null) {
				views[i].close();
				buffers[i].close();
				views[i] = null;
				buffers[i] = null;
			}
		}
	}
}
