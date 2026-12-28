package com.ephemera.render.terrain.vulkan;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.memory.MemoryPressurePolicy;
import com.ephemera.core.terrain.BakedSectionMeshlets;
import com.ephemera.core.terrain.MeshletBaker;
import com.ephemera.core.terrain.MeshletSlabAllocator;
import com.ephemera.render.backend.VulkanEncoderBridge;
import com.ephemera.render.backend.VulkanModernCapabilities;
import com.mojang.blaze3d.systems.DeviceType;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vulkan.VulkanCommandEncoder;
import com.mojang.blaze3d.vulkan.VulkanDevice;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.Arrays;
import java.util.BitSet;
import java.util.concurrent.ConcurrentLinkedQueue;
import net.minecraft.client.Minecraft;
import org.jspecify.annotations.Nullable;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.vma.Vma;
import org.lwjgl.util.vma.VmaAllocationCreateInfo;
import org.lwjgl.util.vma.VmaAllocationInfo;
import org.lwjgl.util.vma.VmaBudget;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;

/**
 * Persistent device-local GPU memory arena for Ephemera's {@code VK_EXT_mesh_shader} terrain
 * engine. Static geometry pools ({@code quadBuf}, {@code meshletBuf}, {@code sectionMetaBuf})
 * reside in VRAM ({@code VMA_MEMORY_USAGE_GPU_ONLY}), while per-frame ring buffers
 * ({@code visibleTasksRing}, {@code cullParamsRing}, {@code meshFrameRing}) are allocated as
 * host-visible mapped ReBAR/SAM buffers ({@code VMA_MEMORY_USAGE_AUTO} +
 * {@code HOST_ACCESS_SEQUENTIAL_WRITE | MAPPED}) — allowing zero-copy direct CPU writes into
 * device-local VRAM on RX 9070 XT and modern RTX GPUs with zero {@code vkCmdUpdateBuffer} or
 * transfer-to-graphics pipeline barriers on steady frames.
 */
final class VulkanMeshArena {
	static final int SECTION_META_BYTES = 64;
	static final int CULL_PARAMS_BYTES = 256;
	static final int MESH_FRAME_BYTES = 112;
	static final int INDIRECT_CMD_BYTES = 24;
	static final int MAX_VISIBLE_MESHLETS_PER_LAYER = 131_072;

	private static final int INITIAL_QUADS = 1_048_576; // 64 MB device-local
	private static final int MEDIUM_VIEW_DISTANCE = 16;
	private static final int LARGE_WORLD_QUADS = INITIAL_QUADS * 4;
	private static final int LARGE_VIEW_DISTANCE = 20;
	private static final int INITIAL_MESHLETS = 262_144; // 4 MB device-local (avoids mid-session grow copy+barriers at RD 20-32)
	private static final int INITIAL_SECTIONS = 32_768; // 2 MB device-local
	private static final int INITIAL_VISIBLE_TASKS = 32_768; // 128 KB/frame
	// 3 submits in flight at uncapped depth 3 + 1 recording frame = 4 ring slots (zero mid-frame wait).
	private static final int RING_FRAMES = 4;
	// Idle staging slabs above the minimum are freed after this long without use.
	private static final long STAGING_TRIM_INTERVAL_NS = 30_000_000_000L;

	static final class GpuBuf {
		long buffer;
		long allocation;
		long byteSize;
		long mappedPtr;
		/** HOST_COHERENT memory: CPU writes are visible to the GPU without vmaFlushAllocation. */
		boolean coherent;
	}

	/**
	 * Section allocations released while the GPU may still read them. Each is tagged with the
	 * submit that recorded its last possible use and freed once that submit completes, however
	 * many frames or submits are in flight. Submits only grow, so the queue stays in retire order.
	 */
	static final class DeferredFrees {
		interface Sink {
			void free(int slot, long quadHandle, long meshletHandle);
		}

		private int[] slots = new int[64];
		private long[] quadHandles = new long[64];
		private long[] meshletHandles = new long[64];
		private long[] retireSubmits = new long[64];
		private int head;
		private int size;

		void add(int slot, long quadHandle, long meshletHandle, long retireSubmit) {
			if (size == slots.length) {
				grow();
			}
			int i = (head + size) & (slots.length - 1);
			slots[i] = slot;
			quadHandles[i] = quadHandle;
			meshletHandles[i] = meshletHandle;
			retireSubmits[i] = retireSubmit;
			size++;
		}

		/** Frees every entry whose submit has completed; returns how many. */
		int reclaim(long completedSubmit, Sink sink) {
			int freed = 0;
			while (size > 0 && retireSubmits[head] <= completedSubmit) {
				sink.free(slots[head], quadHandles[head], meshletHandles[head]);
				head = (head + 1) & (slots.length - 1);
				size--;
				freed++;
			}
			return freed;
		}

		int size() {
			return size;
		}

		void clear() {
			head = 0;
			size = 0;
		}

		private void grow() {
			int n = slots.length;
			int[] s2 = new int[n * 2];
			long[] q2 = new long[n * 2];
			long[] m2 = new long[n * 2];
			long[] r2 = new long[n * 2];
			for (int k = 0; k < size; k++) {
				int i = (head + k) & (n - 1);
				s2[k] = slots[i];
				q2[k] = quadHandles[i];
				m2[k] = meshletHandles[i];
				r2[k] = retireSubmits[i];
			}
			slots = s2;
			quadHandles = q2;
			meshletHandles = m2;
			retireSubmits = r2;
			head = 0;
		}
	}

	/**
	 * Copies from staging into one destination pool, gathered across a drain and recorded as one
	 * {@code vkCmdCopyBuffer} per staging slab instead of one per section.
	 */
	static final class CopyBatch {
		private long[] srcOffsets = new long[256];
		private long[] dstOffsets = new long[256];
		private long[] sizes = new long[256];
		private int count;
		private long minDst = Long.MAX_VALUE;
		private long maxDstEnd;

		void add(long srcGlobalOffset, long dstOffset, long size) {
			if (size <= 0L) {
				return;
			}
			if (count == sizes.length) {
				srcOffsets = Arrays.copyOf(srcOffsets, count * 2);
				dstOffsets = Arrays.copyOf(dstOffsets, count * 2);
				sizes = Arrays.copyOf(sizes, count * 2);
			}
			srcOffsets[count] = srcGlobalOffset;
			dstOffsets[count] = dstOffset;
			sizes[count] = size;
			count++;
			minDst = Math.min(minDst, dstOffset);
			maxDstEnd = Math.max(maxDstEnd, dstOffset + size);
		}

		int count() {
			return count;
		}

		long srcOffset(int i) {
			return srcOffsets[i];
		}

		long dstOffset(int i) {
			return dstOffsets[i];
		}

		long size(int i) {
			return sizes[i];
		}

		/** Smallest destination range covering every pending copy. */
		long minDst() {
			return minDst;
		}

		long dstSpan() {
			return count == 0 ? 0L : maxDstEnd - minDst;
		}

		void clear() {
			count = 0;
			minDst = Long.MAX_VALUE;
			maxDstEnd = 0L;
		}
	}

	private final long vma;
	private final boolean taskShaderMode;
	private final long maxStorageBufferRange;

	// Persistent VRAM pools shared across frames
	final GpuBuf quadBuf;
	final GpuBuf meshletBuf;
	final GpuBuf sectionMetaBuf;

	// 3-frame ring-buffered per-frame ReBAR / mapped buffers (zero vkCmdUpdateBuffer, zero copy)
	private final GpuBuf[] visibleTasksRing = new GpuBuf[RING_FRAMES];
	private final long[] ringTasksVersion = new long[RING_FRAMES];
	private final GpuBuf[] cullParamsRing = new GpuBuf[RING_FRAMES];
	private final GpuBuf[] meshFrameRing = new GpuBuf[RING_FRAMES];
	// Submit that last read each per-frame ring slot, checked before the slot is rewritten.
	private final long[] ringSubmits = new long[RING_FRAMES];
	// Allocated ONLY in Task+Mesh mode: 3-frame ReBAR SSBO holding per-section visibility floats so
	// chunk fading never emits vkCmdCopyBuffer or breaks dynamic render-pass coalescing.
	private final GpuBuf[] sectionVisRing;
	private float[] sectionVisShadow;
	private final VisibilityUpdates[] visUpdates;
	private static final int VIS_DIRTY_OVERFLOW = 2048;

	/** Each mapped buffer needs the latest value once, even if it faded on all three frames. */
	static final class VisibilityUpdates {
		private final BitSet dirty = new BitSet(INITIAL_SECTIONS);
		private boolean full = true;
		int first, last;

		void mark(int slot) {
			if (!full) dirty.set(slot);
		}

		void invalidate() {
			full = true;
			dirty.clear();
		}

		/** Write in ascending address order and expose the range for non-coherent memory. */
		int write(long address, float[] shadow) {
			if (!full && dirty.isEmpty()) return 0;
			int count = full ? shadow.length : dirty.cardinality();
			if (full || count > VIS_DIRTY_OVERFLOW) {
				first = 0;
				last = shadow.length - 1;
				MemoryUtil.memFloatBuffer(address, shadow.length).put(shadow);
				count = shadow.length;
			} else {
				first = dirty.nextSetBit(0);
				for (int slot = first; slot >= 0; slot = dirty.nextSetBit(slot + 1)) {
					MemoryUtil.memPutFloat(address + ((long) slot << 2), shadow[slot]);
					last = slot;
				}
			}
			dirty.clear();
			full = false;
			return count;
		}
	}

	// Allocated ONLY in compute-cull fallback mode (!taskShaderMode)
	private final GpuBuf[] visibleMeshletsRing;
	private final GpuBuf[] indirectCmdRing;

	private int ringSlot;
	private final VulkanStagingSlabs staging;
	// Encoder that queues destruction of staging buffers retired outside a frame call.
	private @Nullable VulkanCommandEncoder destroyEncoder;
	private long lastStagingTrimNs = System.nanoTime();
	private final CopyBatch quadCopies = new CopyBatch();
	private final CopyBatch meshletCopies = new CopyBatch();
	private final CopyBatch metaCopies = new CopyBatch();
	private long copyRegionCapacity;

	private MeshletSlabAllocator quadAlloc = new MeshletSlabAllocator(INITIAL_QUADS);
	private boolean firstWorldFrame = true;
	private MeshletSlabAllocator meshletAlloc = new MeshletSlabAllocator(INITIAL_MESHLETS);
	private int sectionCapacity = INITIAL_SECTIONS;
	private int[] freeSlots = new int[INITIAL_SECTIONS];
	private int freeSlotCount;

	private final DeferredFrees deferredFrees = new DeferredFrees();
	private final DeferredFrees.Sink freeSink = (slot, quadHandle, meshletHandle) -> {
		if (slot >= 0) {
			pushFreeSlot(slot);
		}
		quadAlloc.free(quadHandle);
		meshletAlloc.free(meshletHandle);
	};
	private final ConcurrentLinkedQueue<VulkanMeshSectionHandle> pendingOffThreadFrees = new ConcurrentLinkedQueue<>();
	// Submit that commands recorded now belong to, refreshed on every frame and upload call.
	private long recordSubmit = Long.MIN_VALUE;
	// Process-wide so handles from a replaced arena (device change) never match a new arena's epoch.
	// Arenas are created and reset on the render thread only.
	private static int nextArenaEpoch = 1;
	private int arenaEpoch = nextArenaEpoch++;
	private volatile boolean closed;
	// The compute fallback shares this render-thread scratch with single-region copies.
	static final int VIS_COPY_BATCH = 512;
	private long copyRegionAddr;

	VulkanMeshArena(VulkanDevice device, boolean taskShaderMode) {
		this.vma = device.vma();
		this.taskShaderMode = taskShaderMode;
		long storageLimit = 512L * 1024L * 1024L;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			var props = VkPhysicalDeviceProperties.calloc(stack);
			VK12.vkGetPhysicalDeviceProperties(device.vkDevice().getPhysicalDevice(), props);
			long queried = Integer.toUnsignedLong(props.limits().maxStorageBufferRange());
			if (queried > 0L) {
				storageLimit = queried;
			}
		}
		this.maxStorageBufferRange = storageLimit;
		for (int i = 0; i < INITIAL_SECTIONS; i++) {
			freeSlots[i] = INITIAL_SECTIONS - 1 - i;
		}
		freeSlotCount = INITIAL_SECTIONS;
		Arrays.fill(ringSubmits, Long.MIN_VALUE);
		staging = new VulkanStagingSlabs(new VulkanStagingSlabs.Backing() {
			@Override
			public GpuBuf create(long bytes) {
				return createStagingBuffer(bytes);
			}

			@Override
			public void destroyLater(GpuBuf buffer) {
				long buf = buffer.buffer;
				long alloc = buffer.allocation;
				VulkanCommandEncoder encoder = destroyEncoder;
				if (encoder != null) {
					encoder.queueForDestroy(() -> Vma.vmaDestroyBuffer(vma, buf, alloc));
				} else {
					Vma.vmaDestroyBuffer(vma, buf, alloc);
				}
			}
		});

		visibleMeshletsRing = taskShaderMode ? null : new GpuBuf[RING_FRAMES];
		indirectCmdRing = taskShaderMode ? null : new GpuBuf[RING_FRAMES];
		if (taskShaderMode) {
			sectionVisRing = new GpuBuf[RING_FRAMES];
			sectionVisShadow = new float[INITIAL_SECTIONS];
			Arrays.fill(sectionVisShadow, 1.0f);
			visUpdates = new VisibilityUpdates[RING_FRAMES];
			Arrays.setAll(visUpdates, i -> new VisibilityUpdates());
		} else {
			sectionVisRing = null;
			sectionVisShadow = null;
			visUpdates = null;
		}

		try {
			int ssboFlags = VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
				| VK12.VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK12.VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
			quadBuf = createDeviceBuffer((long) INITIAL_QUADS * MeshletBaker.BYTES_PER_QUAD, ssboFlags);
			meshletBuf = createDeviceBuffer((long) INITIAL_MESHLETS * MeshletBaker.BYTES_PER_MESHLET, ssboFlags);
			sectionMetaBuf = createDeviceBuffer((long) INITIAL_SECTIONS * SECTION_META_BYTES, ssboFlags);

			for (int i = 0; i < RING_FRAMES; i++) {
				visibleTasksRing[i] = createHostWriteBuffer((long) INITIAL_VISIBLE_TASKS * 4L,
					VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
				cullParamsRing[i] = createHostWriteBuffer(CULL_PARAMS_BYTES,
					VK12.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT);
				meshFrameRing[i] = createHostWriteBuffer(MESH_FRAME_BYTES,
					VK12.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT);
				if (taskShaderMode) {
					sectionVisRing[i] = createHostWriteBuffer((long) INITIAL_SECTIONS * 4L,
						VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
				} else {
					visibleMeshletsRing[i] = createDeviceBuffer((long) MAX_VISIBLE_MESHLETS_PER_LAYER * 2L * 4L,
						VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
					indirectCmdRing[i] = createDeviceBuffer(INDIRECT_CMD_BYTES,
						VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK12.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT | VK12.VK_BUFFER_USAGE_TRANSFER_DST_BIT);
				}
			}
			copyRegionCapacity = VIS_COPY_BATCH;
			copyRegionAddr = MemoryUtil.nmemCallocChecked(copyRegionCapacity, VkBufferCopy.SIZEOF);
		} catch (Throwable failure) {
			close(null);
			throw failure;
		}
	}

	GpuBuf visibleTasksBuf() { return visibleTasksRing[ringSlot]; }
	GpuBuf sectionVisBuf() { return sectionVisRing[ringSlot]; }
	GpuBuf visibleMeshletsBuf() { return visibleMeshletsRing[ringSlot]; }
	GpuBuf indirectCmdBuf() { return indirectCmdRing[ringSlot]; }
	GpuBuf cullParamsBuf() { return cullParamsRing[ringSlot]; }
	GpuBuf meshFrameBuf() { return meshFrameRing[ringSlot]; }

	static int worldQuadCapacity(int renderDistance, boolean discrete, long freeBytes, long maxStorageBytes,
			boolean reserveForFirstTurn) {
		if (!discrete || renderDistance < MEDIUM_VIEW_DISTANCE) return INITIAL_QUADS;
		// Keep the same free-memory floor for either reservation. A world can
		// start at 16 chunks before its final view distance takes effect.
		long minFreeBytes = 16L * LARGE_WORLD_QUADS * MeshletBaker.BYTES_PER_QUAD;
		boolean large = renderDistance >= LARGE_VIEW_DISTANCE || (reserveForFirstTurn
			&& maxStorageBytes >= (long) LARGE_WORLD_QUADS * MeshletBaker.BYTES_PER_QUAD);
		int target = large ? LARGE_WORLD_QUADS : INITIAL_QUADS * 2;
		return freeBytes >= minFreeBytes && maxStorageBytes >= (long) target * MeshletBaker.BYTES_PER_QUAD
			? target : INITIAL_QUADS;
	}

	/** At RD 20 a first turn can grow the quad pool twice, copying both old buffers.
	 * Reserve once while the arena is empty. Menus and world unload keep the small pool. */
	private void reserveWorldQuads(VulkanDevice device, VulkanCommandEncoder encoder) {
		// The integrated server can still advertise its startup distance (10) when
		// the first world frame arrives. Remote servers may impose a lasting cap.
		Minecraft mc = Minecraft.getInstance();
		int distance = mc.hasSingleplayerServer() ? mc.options.renderDistance().get()
			: mc.options.getEffectiveRenderDistance();
		boolean discrete = device.getDeviceInfo().type() == DeviceType.DISCRETE;
		if (!discrete || distance < MEDIUM_VIEW_DISTANCE || quadAlloc.used() != 0) return;
		int capacity;
		boolean reserveForFirstTurn;
		try (MemoryStack stack = MemoryStack.stackPush()) {
			var physical = device.vkDevice().getPhysicalDevice();
			var props = VkPhysicalDeviceProperties.calloc(stack);
			VK12.vkGetPhysicalDeviceProperties(physical, props);
			var memory = VkPhysicalDeviceMemoryProperties.calloc(stack);
			VK12.vkGetPhysicalDeviceMemoryProperties(physical, memory);
			var budgets = VmaBudget.calloc(VK12.VK_MAX_MEMORY_HEAPS, stack);
			Vma.vmaGetHeapBudgets(vma, budgets);
			long available = 0;
			for (int i = 0; i < memory.memoryHeapCount(); i++) {
				var heap = memory.memoryHeaps(i);
				if ((heap.flags() & VK12.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) == 0) continue;
				var budget = budgets.get(i);
				available = Math.max(available, Math.min(heap.size(), budget.budget()) - budget.usage());
			}
			// On the 4060 Laptop a world opening at RD 16 can switch to RD 20 after
			// uploads begin. A later grow copies 128 MiB during the first camera turn.
			reserveForFirstTurn = distance < LARGE_VIEW_DISTANCE
				&& props.vendorID() == VulkanModernCapabilities.VENDOR_NVIDIA
				&& props.deviceNameString().contains("RTX 4060 Laptop GPU");
			capacity = worldQuadCapacity(distance, discrete, available,
				Integer.toUnsignedLong(props.limits().maxStorageBufferRange()), reserveForFirstTurn);
		}
		if (capacity <= quadAlloc.capacity()) return;
		int usage = VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK12.VK_BUFFER_USAGE_TRANSFER_DST_BIT
			| VK12.VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
		var fresh = createDeviceBuffer((long) capacity * MeshletBaker.BYTES_PER_QUAD, usage, true);
		if (fresh == null && reserveForFirstTurn && capacity == LARGE_WORLD_QUADS) {
			capacity = INITIAL_QUADS * 2;
			if (capacity <= quadAlloc.capacity()) return;
			fresh = createDeviceBuffer((long) capacity * MeshletBaker.BYTES_PER_QUAD, usage, true);
		}
		if (fresh == null) return;
		replaceDeviceBuffer(encoder, quadBuf, fresh);
		quadAlloc.grow(capacity);
	}

	/**
	 * Advances the per-frame ring, frees section allocations whose last reader has completed, and
	 * trims idle staging slabs.
	 */
	void beginFrame(VulkanDevice device, VulkanCommandEncoder encoder) {
		if (firstWorldFrame) {
			firstWorldFrame = false;
			reserveWorldQuads(device, encoder);
		}
		VulkanEncoderBridge bridge = (VulkanEncoderBridge) encoder;
		destroyEncoder = encoder;
		// Copies gathered by an earlier drain must not wait for a later slab to wrap onto them.
		flushUploads(encoder, bridge);
		recordSubmit = bridge.ephemera$currentSubmitIndex();
		long completed = bridge.ephemera$completedSubmitIndex();
		boolean polled = false;
		ringSlot = (ringSlot + 1) & (RING_FRAMES - 1);
		// One frame per submit keeps the ring safe at any queue depth up to RING_FRAMES - 1. If frames
		// ever outrun submits, poll once and wait for the slot's last reader instead of overwriting it.
		long slotSubmit = ringSubmits[ringSlot];
		if (slotSubmit > completed && slotSubmit < recordSubmit) {
			completed = bridge.ephemera$pollCompletedSubmitIndex();
			polled = true;
			if (slotSubmit > completed) {
				bridge.ephemera$awaitSubmitCompletion(slotSubmit, Long.MAX_VALUE);
				completed = bridge.ephemera$pollCompletedSubmitIndex();
			}
		}
		ringSubmits[ringSlot] = recordSubmit;

		if (EphemeraCommon.config().memoryTrimNativeBuffers) {
			long nowNs = System.nanoTime();
			if (nowNs - lastStagingTrimNs >= STAGING_TRIM_INTERVAL_NS) {
				lastStagingTrimNs = nowNs;
				if (!polled) {
					completed = bridge.ephemera$pollCompletedSubmitIndex();
					polled = true;
				}
				int before = staging.slabCount();
				staging.trim(completed);
				int trimmed = before - staging.slabCount();
				if (trimmed > 0) {
					MemoryPressurePolicy.recordNativeReclaimed(trimmed * VulkanStagingSlabs.SLAB_BYTES);
				}
			}
		}

		if (deferredFrees.size() > 0) {
			if (!polled) {
				completed = bridge.ephemera$pollCompletedSubmitIndex();
			}
			deferredFrees.reclaim(completed, freeSink);
		}

		// Off-thread mesh releases (e.g. worker empty-mesh CompileTask.doTask) join the queue here,
		// tagged with the current submit like any render-thread release.
		VulkanMeshSectionHandle offThread;
		while ((offThread = pendingOffThreadFrees.poll()) != null) {
			deferFreeSectionOnRenderThread(offThread);
		}
	}

	/**
	 * Uploads one baked section's quads, meshlets and 64-byte {@code SectionMeta} into the
	 * persistent device-local arena. The copies are gathered; {@link #flushUploads} records them.
	 *
	 * <p>Task mode copies the baked meshlet words unchanged: they hold section-local quad indices,
	 * and the task shader adds the section's {@code quadBase} from its {@code SectionMeta}. The
	 * compute fallback reads meshlets without their section, so it still tags each with its slot.
	 */
	VulkanMeshSectionHandle uploadSection(VulkanCommandEncoder encoder, VulkanEncoderBridge bridge,
										  BakedSectionMeshlets baked, float initialVisibility) {
		if (closed) {
			return null;
		}
		destroyEncoder = encoder;
		recordSubmit = bridge.ephemera$currentSubmitIndex();
		if (freeSlotCount == 0 && !growSectionMeta(encoder, bridge)) {
			return null;
		}
		long qHandle = quadAlloc.alloc(baked.quadCount);
		if (qHandle == MeshletSlabAllocator.INVALID) {
			if (!growQuadBuffer(encoder, bridge, baked.quadCount)) {
				return null;
			}
			qHandle = quadAlloc.alloc(baked.quadCount);
			if (qHandle == MeshletSlabAllocator.INVALID) {
				return null;
			}
		}
		int totalMeshlets = baked.totalMeshlets();
		long mHandle = meshletAlloc.alloc(totalMeshlets);
		if (mHandle == MeshletSlabAllocator.INVALID) {
			if (!growMeshletBuffer(encoder, bridge, totalMeshlets)) {
				quadAlloc.free(qHandle);
				return null;
			}
			mHandle = meshletAlloc.alloc(totalMeshlets);
			if (mHandle == MeshletSlabAllocator.INVALID) {
				quadAlloc.free(qHandle);
				return null;
			}
		}

		int quadBase = MeshletSlabAllocator.offsetOf(qHandle);
		int meshletBase = MeshletSlabAllocator.offsetOf(mHandle);

		int quadWordCount = baked.quadWordCount();
		int meshletWordCount = baked.meshletWordCount();
		long quadBytes = (long) quadWordCount * 4L;
		long meshletBytes = (long) meshletWordCount * 4L;
		long totalStage = align16(quadBytes) + align16(meshletBytes) + SECTION_META_BYTES;
		long global = staging.reserve(totalStage, recordSubmit, bridge.ephemera$completedSubmitIndex());
		if (global == com.ephemera.core.render.StagingSlabs.INVALID) {
			global = staging.reserve(totalStage, recordSubmit, bridge.ephemera$pollCompletedSubmitIndex());
		}
		if (global == com.ephemera.core.render.StagingSlabs.INVALID) {
			quadAlloc.free(qHandle);
			meshletAlloc.free(mHandle);
			return null;
		}
		int slot = freeSlots[--freeSlotCount];

		GpuBuf stage = staging.buffer(global);
		long stageBase = staging.localOffset(global);
		long ptr = stage.mappedPtr + stageBase;

		if (quadWordCount > 0) {
			MemoryUtil.memIntBuffer(ptr, quadWordCount).put(baked.quadWords, 0, quadWordCount);
		}

		long mPtr = ptr + align16(quadBytes);
		int[] mw = baked.meshletWords;
		if (meshletWordCount > 0) {
			MemoryUtil.memIntBuffer(mPtr, meshletWordCount).put(mw, 0, meshletWordCount);
		}
		if (!taskShaderMode) {
			int slotShift = slot << 10;
			for (int off = 1; off < meshletWordCount; off += 4) {
				MemoryUtil.memPutInt(mPtr + ((long) off << 2), mw[off] | slotShift);
			}
		}

		long sPtr = mPtr + align16(meshletBytes);
		MemoryUtil.memPutInt(sPtr, baked.sectionX);
		MemoryUtil.memPutInt(sPtr + 4L, baked.sectionY);
		MemoryUtil.memPutInt(sPtr + 8L, baked.sectionZ);
		MemoryUtil.memPutInt(sPtr + 12L, baked.layerMask);
		MemoryUtil.memPutFloat(sPtr + 16L, initialVisibility);
		MemoryUtil.memPutFloat(sPtr + 20L, baked.planes[0]);
		MemoryUtil.memPutFloat(sPtr + 24L, baked.planes[1]);
		MemoryUtil.memPutFloat(sPtr + 28L, baked.planes[2]);
		MemoryUtil.memPutFloat(sPtr + 32L, baked.planes[3]);
		MemoryUtil.memPutFloat(sPtr + 36L, baked.planes[4]);
		MemoryUtil.memPutFloat(sPtr + 40L, baked.planes[5]);
		MemoryUtil.memPutInt(sPtr + 44L, quadBase);
		MemoryUtil.memPutInt(sPtr + 48L, meshletBase);
		MemoryUtil.memPutInt(sPtr + 52L, baked.solidMeshletCount);
		MemoryUtil.memPutInt(sPtr + 56L, meshletBase + baked.solidMeshletCount);
		MemoryUtil.memPutInt(sPtr + 60L, baked.cutoutMeshletCount);

		if (!stage.coherent) {
			Vma.vmaFlushAllocation(vma, stage.allocation, stageBase, totalStage);
		}

		long quadDst = (long) quadBase * MeshletBaker.BYTES_PER_QUAD;
		long meshletDst = (long) meshletBase * MeshletBaker.BYTES_PER_MESHLET;
		long metaDst = (long) slot * SECTION_META_BYTES;
		long mOff = align16(quadBytes);
		long sOff = mOff + align16(meshletBytes);
		if (global == Long.MAX_VALUE) {
			// A section larger than a slab: its dedicated buffer is copied out right away.
			flushUploads(encoder, bridge);
			VkCommandBuffer cmd = bridge.ephemera$commandBuffer();
			bridge.ephemera$recordBufferTransferWrite(quadBuf.buffer, quadDst, quadBytes);
			copyRegion(cmd, stage.buffer, 0L, quadBuf.buffer, quadDst, quadBytes);
			bridge.ephemera$recordBufferTransferWrite(meshletBuf.buffer, meshletDst, meshletBytes);
			copyRegion(cmd, stage.buffer, mOff, meshletBuf.buffer, meshletDst, meshletBytes);
			bridge.ephemera$recordBufferTransferWrite(sectionMetaBuf.buffer, metaDst, SECTION_META_BYTES);
			copyRegion(cmd, stage.buffer, sOff, sectionMetaBuf.buffer, metaDst, SECTION_META_BYTES);
			staging.recorded(global, recordSubmit);
		} else {
			quadCopies.add(global, quadDst, quadBytes);
			meshletCopies.add(global + mOff, meshletDst, meshletBytes);
			metaCopies.add(global + sOff, metaDst, SECTION_META_BYTES);
		}
		if (taskShaderMode) {
			recordSectionVisibility(slot, initialVisibility);
		}

		return new VulkanMeshSectionHandle(
			arenaEpoch, slot, qHandle, mHandle, baked.layerMask,
			baked.solidMeshletCount, baked.cutoutMeshletCount,
			baked.sectionX, baked.sectionY, baked.sectionZ, initialVisibility
		);
	}

	/**
	 * Updates per-section {@code visibility} floats for fading sections.
	 * In Task+Mesh mode, writes straight to the CPU shadow + per-ring dirty lists (zero staging
	 * copies, zero GPU barriers); in compute-cull fallback mode, stages copies to {@code sectionMetaBuf}.
	 */
	void uploadVisibilityUpdates(VulkanCommandEncoder encoder, VulkanEncoderBridge bridge, MeshVisibilityBatch updates) {
		int count = updates.size();
		if (count <= 0 || closed) {
			return;
		}
		if (taskShaderMode) {
			for (int i = 0; i < count; i++) {
				recordSectionVisibility(updates.slot(i), updates.value(i));
			}
			updates.uploaded();
			return;
		}
		long bytes = (long) count * 4L;
		recordSubmit = bridge.ephemera$currentSubmitIndex();
		destroyEncoder = encoder;
		long global = staging.reserve(bytes, recordSubmit, bridge.ephemera$completedSubmitIndex());
		if (global == com.ephemera.core.render.StagingSlabs.INVALID) {
			global = staging.reserve(bytes, recordSubmit, bridge.ephemera$pollCompletedSubmitIndex());
		}
		if (global == com.ephemera.core.render.StagingSlabs.INVALID) {
			return;
		}
		GpuBuf stage = staging.buffer(global);
		long stageBase = staging.localOffset(global);
		long ptr = stage.mappedPtr + stageBase;
		for (int i = 0; i < count; i++) {
			MemoryUtil.memPutFloat(ptr + ((long) i << 2), updates.value(i));
		}
		if (!stage.coherent) {
			Vma.vmaFlushAllocation(vma, stage.allocation, stageBase, bytes);
		}
		// Earlier section uploads may still target the same metadata buffer.
		flushUploads(encoder, bridge);
		VkCommandBuffer cmd = bridge.ephemera$commandBuffer();
		bridge.ephemera$recordBufferTransferWrite(sectionMetaBuf.buffer, 0L, sectionMetaBuf.byteSize);
		for (int off = 0; off < count; off += VIS_COPY_BATCH) {
			int batch = writeVisibilityCopies(copyRegionAddr, stageBase, updates, off);
			VK12.nvkCmdCopyBuffer(cmd, stage.buffer, sectionMetaBuf.buffer, batch, copyRegionAddr);
		}
		staging.recorded(global, recordSubmit);
		updates.uploaded();
	}

	static int writeVisibilityCopies(long address, long stageBase, MeshVisibilityBatch updates, int off) {
		int batch = Math.min(VIS_COPY_BATCH, updates.size() - off);
		for (int i = 0; i < batch; i++, address += VkBufferCopy.SIZEOF) {
			int idx = off + i;
			MemoryUtil.memPutLong(address + VkBufferCopy.SRCOFFSET, stageBase + ((long) idx << 2));
			MemoryUtil.memPutLong(address + VkBufferCopy.DSTOFFSET, (long) updates.slot(idx) * SECTION_META_BYTES + 16L);
			MemoryUtil.memPutLong(address + VkBufferCopy.SIZE, 4L);
		}
		return batch;
	}

	/** Flushes pending per-section visibility changes directly into the current ReBAR ring slot. */
	void syncVisibilityRing(VulkanCommandEncoder encoder) {
		if (!taskShaderMode || closed) {
			return;
		}
		long neededBytes = (long) sectionCapacity * 4L;
		GpuBuf prev = sectionVisRing[ringSlot];
		GpuBuf target = ensureHostWriteCapacity(encoder, sectionVisRing, ringSlot, neededBytes,
			VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		VisibilityUpdates updates = visUpdates[ringSlot];
		if (target != prev) updates.invalidate();
		if (updates.write(target.mappedPtr, sectionVisShadow) > 0 && !target.coherent) {
			Vma.vmaFlushAllocation(vma, target.allocation, (long) updates.first << 2,
				(long) (updates.last - updates.first + 1) << 2);
		}
	}

	private void recordSectionVisibility(int slot, float vis) {
		if (slot < 0 || slot >= sectionVisShadow.length || sectionVisShadow[slot] == vis) return;
		sectionVisShadow[slot] = vis;
		for (VisibilityUpdates updates : visUpdates) updates.mark(slot);
	}

	/**
	 * Writes this frame's compact SOLID + CUTOUT task lists (or visible section slots in fallback
	 * mode) directly into the ReBAR host-visible ring buffer — skipped completely when the ring
	 * slot already holds {@code version}! Zero {@code vkCmdCopyBuffer}, zero transfer barrier.
	 */
	void writeTaskLists(VulkanCommandEncoder encoder, int[] solidTasks, int solidCount,
						int[] cutoutTasks, int cutoutCount, long version) {
		int total = solidCount + cutoutCount;
		if (total <= 0 || closed) {
			return;
		}
		if (ringTasksVersion[ringSlot] == version) {
			return;
		}
		long bytes = (long) total * 4L;
		GpuBuf target = ensureHostWriteCapacity(encoder, visibleTasksRing, ringSlot, bytes,
			VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		long ptr = target.mappedPtr;
		if (solidCount > 0) {
			MemoryUtil.memIntBuffer(ptr, solidCount).put(solidTasks, 0, solidCount);
		}
		if (cutoutCount > 0) {
			MemoryUtil.memIntBuffer(ptr + ((long) solidCount << 2), cutoutCount).put(cutoutTasks, 0, cutoutCount);
		}
		if (!target.coherent) {
			Vma.vmaFlushAllocation(vma, target.allocation, 0L, bytes);
		}
		ringTasksVersion[ringSlot] = version;
	}

	void flushAllocation(GpuBuf buf, long bytes) {
		if (!buf.coherent) {
			Vma.vmaFlushAllocation(vma, buf.allocation, 0L, bytes);
		}
	}

	int epoch() {
		return arenaEpoch;
	}

	void deferFreeSection(VulkanMeshSectionHandle handle) {
		if (closed) {
			return;
		}
		if (!RenderSystem.isOnRenderThread()) {
			pendingOffThreadFrees.add(handle);
			return;
		}
		deferFreeSectionOnRenderThread(handle);
	}

	private void deferFreeSectionOnRenderThread(VulkanMeshSectionHandle handle) {
		if (closed || handle.released || handle.arenaEpoch != arenaEpoch) {
			return;
		}
		handle.released = true;
		// Draws recorded into the current submit may still read the section.
		long submit = destroyEncoder instanceof VulkanEncoderBridge bridge
			? bridge.ephemera$currentSubmitIndex() : recordSubmit;
		deferredFrees.add(handle.slot, handle.quadHandle, handle.meshletHandle, submit);
	}

	void resetAllSections(VulkanCommandEncoder encoder) {
		firstWorldFrame = true;
		arenaEpoch = nextArenaEpoch++;
		if (!closed && encoder != null) {
			// Replace persistent VRAM pools with fresh initial-size buffers and queue the old ones
			// for deferred destruction so in-flight GPU submissions can never observe overwritten
			// SectionMeta/Meshlet/Quad memory while still rendering the previous frame.
			int ssboFlags = VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
				| VK12.VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK12.VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
			replaceDeviceBuffer(encoder, quadBuf, (long) INITIAL_QUADS * MeshletBaker.BYTES_PER_QUAD, ssboFlags);
			replaceDeviceBuffer(encoder, meshletBuf, (long) INITIAL_MESHLETS * MeshletBaker.BYTES_PER_MESHLET, ssboFlags);
			replaceDeviceBuffer(encoder, sectionMetaBuf, (long) INITIAL_SECTIONS * SECTION_META_BYTES, ssboFlags);
			quadAlloc = new MeshletSlabAllocator(INITIAL_QUADS);
			meshletAlloc = new MeshletSlabAllocator(INITIAL_MESHLETS);
			sectionCapacity = INITIAL_SECTIONS;
			if (freeSlots.length != INITIAL_SECTIONS) {
				freeSlots = new int[INITIAL_SECTIONS];
			}
			if (taskShaderMode) {
				if (sectionVisShadow.length != INITIAL_SECTIONS) {
					sectionVisShadow = new float[INITIAL_SECTIONS];
				}
				Arrays.fill(sectionVisShadow, 1.0f);
				for (VisibilityUpdates updates : visUpdates) updates.invalidate();
			}
		} else {
			quadAlloc.clear();
			meshletAlloc.clear();
			if (taskShaderMode && sectionVisShadow != null) {
				Arrays.fill(sectionVisShadow, 1.0f);
				for (VisibilityUpdates updates : visUpdates) updates.invalidate();
			}
		}
		freeSlotCount = sectionCapacity;
		for (int i = 0; i < sectionCapacity; i++) {
			freeSlots[i] = sectionCapacity - 1 - i;
		}
		deferredFrees.clear();
		quadCopies.clear();
		meshletCopies.clear();
		metaCopies.clear();
		pendingOffThreadFrees.clear();
		Arrays.fill(ringTasksVersion, 0L);
		if (staging != null && encoder instanceof VulkanEncoderBridge b) {
			int before = staging.slabCount();
			staging.trim(b.ephemera$pollCompletedSubmitIndex());
			int trimmed = before - staging.slabCount();
			if (trimmed > 0) {
				MemoryPressurePolicy.recordNativeReclaimed(trimmed * VulkanStagingSlabs.SLAB_BYTES);
			}
		}
	}

	private void replaceDeviceBuffer(VulkanCommandEncoder encoder, GpuBuf target, long newBytes, int usage) {
		replaceDeviceBuffer(encoder, target, createDeviceBuffer(newBytes, usage));
	}

	private void replaceDeviceBuffer(VulkanCommandEncoder encoder, GpuBuf target, GpuBuf fresh) {
		long oldBuf = target.buffer;
		long oldAlloc = target.allocation;
		target.buffer = fresh.buffer;
		target.allocation = fresh.allocation;
		target.byteSize = fresh.byteSize;
		if (oldBuf != 0L) {
			encoder.queueForDestroy(() -> Vma.vmaDestroyBuffer(vma, oldBuf, oldAlloc));
		}
	}

	/** A null encoder is only used to roll back allocations that were never recorded in commands. */
	void close(@Nullable VulkanCommandEncoder encoder) {
		if (closed) {
			return;
		}
		closed = true;
		destroyEncoder = null;
		pendingOffThreadFrees.clear();
		if (copyRegionAddr != 0L) {
			MemoryUtil.nmemFree(copyRegionAddr);
			copyRegionAddr = 0L;
		}
		if (encoder != null) {
			encoder.queueForDestroy(this::destroyBuffers);
		} else {
			destroyBuffers();
		}
	}

	private void destroyBuffers() {
		destroyBuffer(quadBuf);
		destroyBuffer(meshletBuf);
		destroyBuffer(sectionMetaBuf);
		if (staging != null) {
			staging.forEachBuffer(this::destroyBuffer);
		}
		destroyRing(visibleTasksRing);
		destroyRing(cullParamsRing);
		destroyRing(meshFrameRing);
		destroyRing(sectionVisRing);
		destroyRing(visibleMeshletsRing);
		destroyRing(indirectCmdRing);
	}

	private void destroyRing(GpuBuf @Nullable [] ring) {
		if (ring != null) {
			for (GpuBuf buffer : ring) {
				destroyBuffer(buffer);
			}
		}
	}

	private void destroyBuffer(@Nullable GpuBuf buffer) {
		if (buffer != null) {
			Vma.vmaDestroyBuffer(vma, buffer.buffer, buffer.allocation);
		}
	}

	private GpuBuf ensureHostWriteCapacity(VulkanCommandEncoder encoder, GpuBuf[] ring, int slot, long bytes, int usage) {
		GpuBuf target = ring[slot];
		if (bytes <= target.byteSize) {
			return target;
		}
		long newSize = Long.highestOneBit(bytes) << 1;
		GpuBuf grown = createHostWriteBuffer(newSize, usage);
		long oldBuf = target.buffer;
		long oldAlloc = target.allocation;
		ring[slot] = grown;
		encoder.queueForDestroy(() -> Vma.vmaDestroyBuffer(vma, oldBuf, oldAlloc));
		return grown;
	}

	private boolean growQuadBuffer(VulkanCommandEncoder encoder, VulkanEncoderBridge bridge, int needed) {
		int nextCap = Math.max(quadAlloc.capacity() * 2, quadAlloc.capacity() + needed * 2);
		long newBytes = (long) nextCap * MeshletBaker.BYTES_PER_QUAD;
		long capBytes = Math.min(512L * 1024L * 1024L, maxStorageBufferRange);
		if (newBytes > capBytes) {
			return false;
		}
		growDeviceBuffer(encoder, bridge, quadBuf, newBytes);
		quadAlloc.grow(nextCap);
		return true;
	}

	private boolean growMeshletBuffer(VulkanCommandEncoder encoder, VulkanEncoderBridge bridge, int needed) {
		int nextCap = Math.max(meshletAlloc.capacity() * 2, meshletAlloc.capacity() + needed * 2);
		long newBytes = (long) nextCap * MeshletBaker.BYTES_PER_MESHLET;
		long capBytes = Math.min(64L * 1024L * 1024L, maxStorageBufferRange);
		if (newBytes > capBytes) {
			return false;
		}
		growDeviceBuffer(encoder, bridge, meshletBuf, newBytes);
		meshletAlloc.grow(nextCap);
		return true;
	}

	private boolean growSectionMeta(VulkanCommandEncoder encoder, VulkanEncoderBridge bridge) {
		int oldCap = sectionCapacity;
		int nextCap = oldCap * 2;
		long newBytes = (long) nextCap * SECTION_META_BYTES;
		if (nextCap > 1_048_576 || newBytes > maxStorageBufferRange) {
			return false;
		}
		growDeviceBuffer(encoder, bridge, sectionMetaBuf, newBytes);
		freeSlots = Arrays.copyOf(freeSlots, nextCap);
		for (int i = oldCap; i < nextCap; i++) {
			freeSlots[freeSlotCount++] = nextCap - 1 - (i - oldCap);
		}
		if (taskShaderMode) {
			float[] grownShadow = Arrays.copyOf(sectionVisShadow, nextCap);
			Arrays.fill(grownShadow, oldCap, nextCap, 1.0f);
			sectionVisShadow = grownShadow;
			for (VisibilityUpdates updates : visUpdates) updates.invalidate();
		}
		sectionCapacity = nextCap;
		return true;
	}

	private void growDeviceBuffer(VulkanCommandEncoder encoder, VulkanEncoderBridge bridge, GpuBuf target, long newBytes) {
		// Gathered copies still address the old buffer; record them before it is copied over.
		flushUploads(encoder, bridge);
		int ssboFlags = VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
			| VK12.VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK12.VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
		GpuBuf grown = createDeviceBuffer(newBytes, ssboFlags);
		long oldBuf = target.buffer;
		long oldAlloc = target.allocation;
		long oldSize = target.byteSize;
		target.buffer = grown.buffer;
		target.allocation = grown.allocation;
		target.byteSize = grown.byteSize;
		encoder.queueForDestroy(() -> Vma.vmaDestroyBuffer(vma, oldBuf, oldAlloc));
		// Acquire the command buffer BEFORE flushing barriers so any suspended dynamic render pass
		// is closed first (VUID-vkCmdPipelineBarrier-renderPass-06189) and pending graphics/transfer
		// barriers are flushed ahead of the old->grown buffer copy.
		VkCommandBuffer cmd = bridge.ephemera$commandBuffer();
		bridge.ephemera$flushBarriers();
		bridge.ephemera$recordBufferTransferWrite(grown.buffer, 0L, oldSize);
		copyRegion(cmd, oldBuf, 0L, grown.buffer, 0L, oldSize);
		// Flush immediately so subsequent section uploads into coalesced free holes (< oldSize)
		// cannot race with the old->grown copy on the same command buffer (WAW transfer hazard).
		bridge.ephemera$flushBarriers();
	}

	/**
	 * Records every gathered section copy: one {@code vkCmdCopyBuffer} per destination pool and
	 * staging slab. Call after a drain, before draws read the pools, and before a pool is replaced.
	 */
	void flushUploads(VulkanCommandEncoder encoder, VulkanEncoderBridge bridge) {
		if (closed || quadCopies.count() + meshletCopies.count() + metaCopies.count() == 0) {
			return;
		}
		recordSubmit = bridge.ephemera$currentSubmitIndex();
		VkCommandBuffer cmd = bridge.ephemera$commandBuffer();
		recordCopies(cmd, bridge, quadCopies, quadBuf);
		recordCopies(cmd, bridge, meshletCopies, meshletBuf);
		recordCopies(cmd, bridge, metaCopies, sectionMetaBuf);
	}

	private void recordCopies(VkCommandBuffer cmd, VulkanEncoderBridge bridge, CopyBatch batch, GpuBuf dst) {
		int count = batch.count();
		if (count == 0) {
			return;
		}
		if (copyRegionCapacity < count) {
			long grown = Math.max(count, copyRegionCapacity * 2L);
			long addr = MemoryUtil.nmemRealloc(copyRegionAddr, grown * VkBufferCopy.SIZEOF);
			if (addr == 0L) {
				throw new OutOfMemoryError("mesh arena copy regions");
			}
			copyRegionAddr = addr;
			copyRegionCapacity = grown;
		}
		bridge.ephemera$recordBufferTransferWrite(dst.buffer, batch.minDst(), batch.dstSpan());
		// Runs that read the same slab become one copy command.
		int runStart = 0;
		while (runStart < count) {
			GpuBuf src = staging.buffer(batch.srcOffset(runStart));
			int n = 0;
			int i = runStart;
			for (; i < count && staging.buffer(batch.srcOffset(i)) == src; i++, n++) {
				long region = copyRegionAddr + (long) n * VkBufferCopy.SIZEOF;
				MemoryUtil.memPutLong(region + VkBufferCopy.SRCOFFSET, staging.localOffset(batch.srcOffset(i)));
				MemoryUtil.memPutLong(region + VkBufferCopy.DSTOFFSET, batch.dstOffset(i));
				MemoryUtil.memPutLong(region + VkBufferCopy.SIZE, batch.size(i));
				staging.recorded(batch.srcOffset(i), recordSubmit);
			}
			VK12.nvkCmdCopyBuffer(cmd, src.buffer, dst.buffer, n, copyRegionAddr);
			runStart = i;
		}
		batch.clear();
	}

	private void pushFreeSlot(int slot) {
		if (freeSlotCount == freeSlots.length) {
			freeSlots = Arrays.copyOf(freeSlots, freeSlots.length * 2);
		}
		freeSlots[freeSlotCount++] = slot;
	}

	private GpuBuf createDeviceBuffer(long byteSize, int usage) {
		return createDeviceBuffer(byteSize, usage, false);
	}

	private @Nullable GpuBuf createDeviceBuffer(long byteSize, int usage, boolean optional) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkBufferCreateInfo bufInfo = VkBufferCreateInfo.calloc(stack)
				.sType$Default()
				.size(byteSize)
				.usage(usage)
				.sharingMode(VK12.VK_SHARING_MODE_EXCLUSIVE);
			VmaAllocationCreateInfo allocInfo = VmaAllocationCreateInfo.calloc(stack)
				.usage(Vma.VMA_MEMORY_USAGE_GPU_ONLY);
			if (optional) allocInfo.flags(Vma.VMA_ALLOCATION_CREATE_WITHIN_BUDGET_BIT);
			LongBuffer pBuf = stack.callocLong(1);
			PointerBuffer pAlloc = stack.callocPointer(1);
			int res = Vma.vmaCreateBuffer(vma, bufInfo, allocInfo, pBuf, pAlloc, null);
			if (res != VK12.VK_SUCCESS) {
				if (optional) return null;
				throw new IllegalStateException("vmaCreateBuffer (device) failed: " + res);
			}
			GpuBuf b = new GpuBuf();
			b.buffer = pBuf.get(0);
			b.allocation = pAlloc.get(0);
			b.byteSize = byteSize;
			return b;
		}
	}

	/**
	 * Allocates a persistently mapped sequential-write buffer using {@code VMA_MEMORY_USAGE_AUTO},
	 * landing directly in {@code DEVICE_LOCAL | HOST_VISIBLE} ReBAR VRAM on RX 9070 XT / RTX GPUs.
	 */
	private GpuBuf createHostWriteBuffer(long byteSize, int usage) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkBufferCreateInfo bufInfo = VkBufferCreateInfo.calloc(stack)
				.sType$Default()
				.size(byteSize)
				.usage(usage)
				.sharingMode(VK12.VK_SHARING_MODE_EXCLUSIVE);
			VmaAllocationCreateInfo allocInfo = VmaAllocationCreateInfo.calloc(stack)
				.usage(Vma.VMA_MEMORY_USAGE_AUTO)
				.flags(Vma.VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT
					| Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT);
			LongBuffer pBuf = stack.callocLong(1);
			PointerBuffer pAlloc = stack.callocPointer(1);
			VmaAllocationInfo outInfo = VmaAllocationInfo.calloc(stack);
			int res = Vma.vmaCreateBuffer(vma, bufInfo, allocInfo, pBuf, pAlloc, outInfo);
			if (res != VK12.VK_SUCCESS) {
				throw new IllegalStateException("vmaCreateBuffer (hostWrite) failed: " + res);
			}
			long mapped = outInfo.pMappedData();
			if (mapped == 0L) {
				Vma.vmaDestroyBuffer(vma, pBuf.get(0), pAlloc.get(0));
				throw new IllegalStateException("vmaCreateBuffer hostWrite returned null mapped pointer");
			}
			GpuBuf b = new GpuBuf();
			b.buffer = pBuf.get(0);
			b.allocation = pAlloc.get(0);
			b.byteSize = byteSize;
			b.mappedPtr = mapped;
			b.coherent = isCoherent(outInfo.memoryType(), stack);
			return b;
		}
	}

	private GpuBuf createStagingBuffer(long byteSize) {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkBufferCreateInfo bufInfo = VkBufferCreateInfo.calloc(stack)
				.sType$Default()
				.size(byteSize)
				.usage(VK12.VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
				.sharingMode(VK12.VK_SHARING_MODE_EXCLUSIVE);
			VmaAllocationCreateInfo allocInfo = VmaAllocationCreateInfo.calloc(stack)
				.usage(Vma.VMA_MEMORY_USAGE_CPU_TO_GPU)
				.flags(Vma.VMA_ALLOCATION_CREATE_MAPPED_BIT);
			LongBuffer pBuf = stack.callocLong(1);
			PointerBuffer pAlloc = stack.callocPointer(1);
			VmaAllocationInfo outInfo = VmaAllocationInfo.calloc(stack);
			int res = Vma.vmaCreateBuffer(vma, bufInfo, allocInfo, pBuf, pAlloc, outInfo);
			if (res != VK12.VK_SUCCESS) {
				throw new IllegalStateException("vmaCreateBuffer (staging) failed: " + res);
			}
			long mapped = outInfo.pMappedData();
			if (mapped == 0L) {
				Vma.vmaDestroyBuffer(vma, pBuf.get(0), pAlloc.get(0));
				throw new IllegalStateException("vmaCreateBuffer staging returned null mapped pointer");
			}
			GpuBuf b = new GpuBuf();
			b.buffer = pBuf.get(0);
			b.allocation = pAlloc.get(0);
			b.byteSize = byteSize;
			b.mappedPtr = mapped;
			b.coherent = isCoherent(outInfo.memoryType(), stack);
			return b;
		}
	}

	private boolean isCoherent(int memoryType, MemoryStack stack) {
		IntBuffer pFlags = stack.callocInt(1);
		Vma.vmaGetMemoryTypeProperties(vma, memoryType, pFlags);
		return (pFlags.get(0) & VK12.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) != 0;
	}

	private void copyRegion(VkCommandBuffer cmd, long src, long srcOff, long dst, long dstOff, long size) {
		if (size <= 0L) {
			return;
		}
		long regionAddr = copyRegionAddr;
		if (regionAddr != 0L) {
			MemoryUtil.memPutLong(regionAddr + VkBufferCopy.SRCOFFSET, srcOff);
			MemoryUtil.memPutLong(regionAddr + VkBufferCopy.DSTOFFSET, dstOff);
			MemoryUtil.memPutLong(regionAddr + VkBufferCopy.SIZE, size);
			VK12.nvkCmdCopyBuffer(cmd, src, dst, 1, regionAddr);
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush()) {
			VkBufferCopy.Buffer region = VkBufferCopy.calloc(1, stack)
				.srcOffset(srcOff)
				.dstOffset(dstOff)
				.size(size);
			VK12.vkCmdCopyBuffer(cmd, src, dst, region);
		}
	}

	private static long align16(long v) {
		return (v + 15L) & ~15L;
	}
}
