package com.ephemera.render.instancing;

import com.ephemera.core.render.RetiringPool;
import com.ephemera.core.render.SubmitDepth;
import com.ephemera.render.backend.GlWriteLease;
import com.ephemera.render.backend.SubmitIndexedFence;
import com.ephemera.render.backend.VulkanPersistentWriteAccess;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.buffers.GpuFence;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/** Render-thread upload slots shared by both instancing paths. No polling on indexed backends. */
final class InstanceBuffers {
	private InstanceBuffers() {}

	private static final int MIN_BUFFER_BYTES = 64 * 1024;
	private static final int MIN_INFO_BYTES = 4096;
	private static final int MAX_SLOTS = 32;

	/**
	 * A texel buffer plus its info uniform buffer, retired together. {@link Slot#submit} is the submit
	 * that last reads it; {@link Slot#fence} is used only when the backend's fences carry no index.
	 */
	static final class Slot implements AutoCloseable {
		@Nullable GpuBuffer texels;
		long texelBytes;
		@Nullable GpuBuffer info;
		long infoBytes;
		long submit = UNSTAMPED;
		@Nullable GpuFence fence;

		private GpuBufferSlice.MappedView view;
		private VulkanPersistentWriteAccess persistent;
		private GpuBufferSlice[] modelSlices;
		private GpuBufferSlice[] particleSlices;
		long address;

		// Each slot has only one writer, and only after retirement. Keep a stable capacity
		// view for varying particle counts, but flush just the written prefix on explicit GL.
		Slot write(GpuBuffer buffer, long used) {
			if (used <= 0 || used > buffer.size()) throw new IllegalArgumentException("Invalid upload size");
			if (buffer instanceof VulkanPersistentWriteAccess vk) {
				ByteBuffer data = vk.ephemera$borrowPersistentWrite(0, buffer.size());
				if (data != null) {
					persistent = vk;
					address = MemoryUtil.memAddress(data);
					return this;
				}
			}
			view = buffer instanceof GlWriteLease gl ? gl.ephemera$writePrefix(used, buffer.size()) : null;
			if (view == null) view = buffer.map(0, used, false, true);
			address = MemoryUtil.memAddress(view.data());
			return this;
		}

		@Override
		public void close() {
			if (persistent != null) {
				persistent.ephemera$releasePersistentWrite();
				persistent = null;
			} else {
				view.close();
				view = null;
			}
		}

		GpuBufferSlice uniform(long offset, int bytes, int alignment) {
			int stride = (bytes + alignment - 1) / alignment * alignment;
			int index = (int) (offset / stride);
			boolean model = bytes == InstancedGpu.MODEL_INFO_BYTES;
			GpuBufferSlice[] slices = model ? modelSlices : particleSlices;
			if (slices == null) {
				slices = new GpuBufferSlice[(int) ((infoBytes + stride - 1) / stride)];
				if (model) modelSlices = slices;
				else particleSlices = slices;
			}
			if (slices[index] == null) slices[index] = info.slice(offset, bytes);
			return slices[index];
		}

		/** Marks the slot as read by the current submit. Only where no render pass is open. */
		void stamp() {
			if (clockExact) {
				submit = clockSubmit;
				if (fence != null) {
					fence.close();
					fence = null;
				}
				return;
			}
			submit = UNSTAMPED;
			if (fence != null) {
				fence.close();
			}
			fence = RenderSystem.getDevice().createCommandEncoder().createFence();
		}

		boolean stamped() {
			return submit != UNSTAMPED || fence != null;
		}
	}

	private static final long UNSTAMPED = -1L;
	/** Submit being recorded and newest known-complete submit, read once per finish hook. */
	private static long clockSubmit = UNSTAMPED;
	private static long clockCompleted = Long.MIN_VALUE;
	private static boolean clockExact;
	private static boolean reportRetirement = System.getProperty("ephemera.bench.runId") != null;

	/**
	 * Reads the current submit index from the encoder's shared fence (no GPU call; one cached
	 * object per submit on both backends). Only where no render pass is open.
	 */
	private static void readClock() {
		GpuFence fence = RenderSystem.getDevice().createCommandEncoder().createFence();
		if (reportRetirement) {
			reportRetirement = false;
			org.slf4j.LoggerFactory.getLogger("Ephemera/Instancing").info("Instance retirement indexed={}, fence={}",
				fence instanceof SubmitIndexedFence, fence.getClass().getSimpleName());
		}
		if (fence instanceof SubmitIndexedFence indexed) {
			clockSubmit = indexed.ephemera$submitIndex();
			clockCompleted = indexed.ephemera$knownCompletedSubmit();
			clockExact = true;
		} else {
			fence.close();
			clockExact = false;
		}
	}

	private static final RetiringPool.Retirement<Slot> RETIREMENT = new RetiringPool.Retirement<>() {
		@Override
		public boolean done(Slot slot) {
			GpuFence fence = slot.fence;
			if (fence == null) {
				return slot.submit == UNSTAMPED || SubmitDepth.retired(slot.submit, clockSubmit, clockCompleted);
			}
			if (!fence.awaitCompletion(0L)) {
				return false;
			}
			fence.close();
			slot.fence = null;
			return true;
		}

		@Override
		public void destroy(Slot slot) {
			if (slot.texels != null) slot.texels.close();
			if (slot.info != null) slot.info.close();
			if (slot.fence != null) slot.fence.close();
			slot.texels = null;
			slot.info = null;
			slot.fence = null;
			slot.submit = UNSTAMPED;
		}
	};
	private static final RetiringPool<Slot> POOL = new RetiringPool<>(RETIREMENT, MAX_SLOTS);

	private static final ArrayList<Slot> RETIRED_ARENAS = new ArrayList<>();
	/**
	 * Buffers retired while a render pass may still be open: Blaze3D rejects a fence there, and
	 * draws already recorded in that pass may read them. The next {@code finish*} hook, which runs
	 * after the pass closes, fences them and only then lets them retire.
	 */
	private static final ArrayList<Slot> UNFENCED_ARENAS = new ArrayList<>();
	private static final ArrayList<Slot> UNFENCED_SLOTS = new ArrayList<>();
	private static final ArrayList<Slot> SNAPSHOTS_USED = new ArrayList<>();

	public static boolean hasUploadCapacity() {
		POOL.poll();
		return POOL.freeCount() + (MAX_SLOTS - POOL.live()) >= 4;
	}

	private static final Fit FIT = new Fit();

	private static final class Fit implements Predicate<Slot>, ToLongFunction<Slot> {
		long min, max, info;

		@Override
		public boolean test(Slot slot) {
			return slot.texelBytes >= min && slot.texelBytes <= max && slot.infoBytes >= info;
		}

		@Override
		public long applyAsLong(Slot slot) {
			// Most uploads fit the minimum pair. Stop scanning immediately in that case.
			return Math.max(0L, slot.texelBytes - Math.max(MIN_BUFFER_BYTES, min))
				+ Math.max(0L, slot.infoBytes - Math.max(MIN_INFO_BYTES, info));
		}
	}

	/**
	 * A slot whose texel buffer holds {@code texelBytes} and whose whole size, viewed as
	 * {@code elementBytes}-sized texels, stays within the device's texel buffer limit.
	 */
	static @Nullable Slot acquire(long texelBytes, int elementBytes, long infoBytes) {
		long limitBytes = (long) InstancedGpu.maxInstanceTexels() * elementBytes;
		if (texelBytes > limitBytes) {
			return null;
		}
		long needTexels = Math.max(MIN_BUFFER_BYTES, Long.highestOneBit(Math.max(1L, texelBytes) - 1L) << 1);
		long wantTexels = Math.min(needTexels, limitBytes);
		long wantInfo = Math.max(MIN_INFO_BYTES, Long.highestOneBit(Math.max(1L, infoBytes) - 1L) << 1);
		Slot slot = takeReusable(POOL, texelBytes, Math.min(limitBytes, wantTexels * 4L), infoBytes);
		if (slot != null) {
			return slot;
		}
		if (!POOL.canCreate()) {
			return null;
		}
		GpuDevice device = RenderSystem.getDevice();
		slot = new Slot();
		slot.texels = device.createBuffer(() -> "Ephemera instance texels", TEXEL_USAGE, wantTexels);
		slot.texelBytes = wantTexels;
		try {
			slot.info = device.createBuffer(() -> "Ephemera instance info",
				GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_MAP_WRITE, wantInfo);
		} catch (Throwable t) {
			slot.texels.close();
			slot.texels = null;
			throw t;
		}
		slot.infoBytes = wantInfo;
		POOL.created();
		return slot;
	}

	private static final int TEXEL_USAGE = GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_MAP_WRITE;

	static @Nullable Slot takeReusable(RetiringPool<Slot> pool, long min, long max, long info) {
		FIT.min = min;
		FIT.max = max;
		FIT.info = info;
		return pool.acquire(FIT, FIT);
	}

	/** Fences buffers retired during a render pass; call only where no render pass is open. */
	private static void fenceDeferred() {
		for (int i = 0, n = UNFENCED_ARENAS.size(); i < n; i++) {
			Slot slot = UNFENCED_ARENAS.get(i);
			slot.stamp();
			RETIRED_ARENAS.add(slot);
		}
		UNFENCED_ARENAS.clear();
		for (int i = 0, n = UNFENCED_SLOTS.size(); i < n; i++) {
			Slot slot = UNFENCED_SLOTS.get(i);
			slot.stamp();
			POOL.retire(slot);
		}
		UNFENCED_SLOTS.clear();
	}

	static void pollRetiredArenas() {
		for (int i = RETIRED_ARENAS.size() - 1; i >= 0; i--) {
			Slot slot = RETIRED_ARENAS.get(i);
			if (RETIREMENT.done(slot)) {
				RETIREMENT.destroy(slot);
				RETIRED_ARENAS.remove(i);
			}
		}
	}

	static void markSnapshotUsed(Slot slot) {
		if (!SNAPSHOTS_USED.contains(slot)) {
			SNAPSHOTS_USED.add(slot);
		}
	}

	/**
	 * Returns a snapshot's slot to the pool once a fence covers every frame that read it; a slot
	 * never fenced yet waits for the next {@code finish*} hook, since a render pass may be open here.
	 */
	public static void releaseSnapshot(ParticleGpuSnapshot snapshot) {
		if (snapshot.gpu instanceof Slot slot) {
			if (SNAPSHOTS_USED.remove(slot) || !slot.stamped()) {
				UNFENCED_SLOTS.add(slot);
			} else {
				POOL.retire(slot);
			}
		}
		snapshot.gpu = null;
		snapshot.gpuVersion = 0L;
	}

	static void retireArena(GpuBuffer buffer) {
		Slot retired = new Slot();
		retired.texels = buffer;
		UNFENCED_ARENAS.add(retired);
	}

	/** Returns a freshly acquired slot that failed before any draw read it. */
	static void releaseUnused(Slot slot) {
		if (slot != null) {
			POOL.retire(slot);
		}
	}

	/** Reclaims completed retired arenas and frees idle pooled GPU slots. */
	static void trimFree() {
		pollRetiredArenas();
		POOL.trimFree();
	}

	/** World unload (outside any render pass): fences deferred buffers and trims free slots. */
	static void onWorldUnload() {
		finish(null, false);
		trimFree();
	}

	/** Vulkan buffer close enqueues destruction on the still-live command encoder. */
	static void closeDevice() {
		if (ParticleGpuFrame.gpu instanceof Slot current) POOL.retire(current);
		ParticleGpuFrame.gpu = null;
		for (Slot slot : UNFENCED_SLOTS) POOL.retire(slot);
		UNFENCED_SLOTS.clear();
		SNAPSHOTS_USED.clear();
		POOL.enqueueForDeviceClose();
		for (Slot slot : RETIRED_ARENAS) RETIREMENT.destroy(slot);
		for (Slot slot : UNFENCED_ARENAS) RETIREMENT.destroy(slot);
		RETIRED_ARENAS.clear();
		UNFENCED_ARENAS.clear();
	}

	static void finish(Object gpu, boolean particles) {
		if (gpu == null && UNFENCED_ARENAS.isEmpty() && UNFENCED_SLOTS.isEmpty()
				&& (!particles || SNAPSHOTS_USED.isEmpty())) return;
		readClock();
		fenceDeferred();
		if (gpu instanceof Slot slot) {
			slot.stamp();
			POOL.retire(slot);
		}
		if (particles) {
			for (int i = 0; i < SNAPSHOTS_USED.size(); i++) SNAPSHOTS_USED.get(i).stamp();
			SNAPSHOTS_USED.clear();
		}
	}
}
