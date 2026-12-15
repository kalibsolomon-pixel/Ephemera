package com.ephemera.render.terrain.vulkan;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.memory.MemoryPressurePolicy;
import com.ephemera.core.terrain.BakedSectionMeshlets;
import com.ephemera.core.terrain.MeshletBaker;
import com.ephemera.core.terrain.MeshletSlabAllocator;
import com.ephemera.render.backend.VulkanEncoderBridge;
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
	private static final int RING_FRAMES = 3;
	private static final int INITIAL_STAGING_BYTES = 8 * 1024 * 1024; // 8 MB/frame (avoids arena-switch staging grow/shrink thrash)
	private static final int DEFER_FRAMES = 4;

	static final class GpuBuf {
		long buffer;
		long allocation;
		long byteSize;
		long mappedPtr;
		/** HOST_COHERENT memory: CPU writes are visible to the GPU without vmaFlushAllocation. */
		boolean coherent;
	}

	private static final class DeferredFreeQueue {
		int[] slots = new int[64];
		long[] quadHandles = new long[64];
		long[] meshletHandles = new long[64];
		int count;

		void add(int slot, long quadHandle, long meshletHandle) {
			if (count == slots.length) {
				int next = count * 2;
				slots = Arrays.copyOf(slots, next);
				quadHandles = Arrays.copyOf(quadHandles, next);
				meshletHandles = Arrays.copyOf(meshletHandles, next);
			}
			slots[count] = slot;
			quadHandles[count] = quadHandle;
			meshletHandles[count] = meshletHandle;
			count++;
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
	private final GpuBuf[] stagingRing = new GpuBuf[RING_FRAMES];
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

	private static final long STAGING_SHRINK_IDLE_NS = 120_000_000_000L; // 120 s idle before shrinking staging ring
	private int ringSlot;
	private final StagingCursor staging = new StagingCursor();
	private final long[] stagingLastUsage = new long[RING_FRAMES];
	private final long[] stagingIdleSinceNs = new long[RING_FRAMES];
	// Frames left in which a reset lets an idle staging slot shrink without waiting for the idle timer.
	// One pass around the ring, so each slot gets exactly one early-shrink chance per reset.
	private int resetShrinkFrames;

	static final class StagingCursor {
		private long offset;
		private long retiredBytes;

		long replacementBytes(long capacity, long aligned) {
			if (offset + aligned <= capacity) return 0;
			// Earlier transfers still refer to their original buffers. Double the capacity
			// or fit the entire burst so far, whichever would cover the next similar frame.
			return Math.max(capacity * 2, retiredBytes + offset + aligned);
		}

		void replaced() {
			retiredBytes += offset;
			offset = 0;
		}

		long reserve(long aligned) {
			long start = offset;
			offset += aligned;
			return start;
		}

		long finishFrame() {
			long usage = retiredBytes + offset;
			retiredBytes = 0;
			offset = 0;
			return usage;
		}
	}

	private MeshletSlabAllocator quadAlloc = new MeshletSlabAllocator(INITIAL_QUADS);
	private boolean firstWorldFrame = true;
	private MeshletSlabAllocator meshletAlloc = new MeshletSlabAllocator(INITIAL_MESHLETS);
	private int sectionCapacity = INITIAL_SECTIONS;
	private int[] freeSlots = new int[INITIAL_SECTIONS];
	private int freeSlotCount;

	private final DeferredFreeQueue[] deferRings = new DeferredFreeQueue[DEFER_FRAMES];
	private final ConcurrentLinkedQueue<VulkanMeshSectionHandle> pendingOffThreadFrees = new ConcurrentLinkedQueue<>();
	private int frameCounter;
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
		for (int i = 0; i < DEFER_FRAMES; i++) {
			deferRings[i] = new DeferredFreeQueue();
		}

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
				stagingRing[i] = createStagingBuffer(INITIAL_STAGING_BYTES);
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
			copyRegionAddr = MemoryUtil.nmemCallocChecked(taskShaderMode ? 1L : VIS_COPY_BATCH, VkBufferCopy.SIZEOF);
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

	static int worldQuadCapacity(int renderDistance, boolean discrete, long freeBytes, long maxStorageBytes) {
		if (!discrete || renderDistance < MEDIUM_VIEW_DISTANCE) return INITIAL_QUADS;
		// Keep the same free-memory floor for either reservation. A world can
		// start at 16 chunks before its final view distance takes effect.
		long minFreeBytes = 16L * LARGE_WORLD_QUADS * MeshletBaker.BYTES_PER_QUAD;
		int target = renderDistance >= LARGE_VIEW_DISTANCE ? LARGE_WORLD_QUADS : INITIAL_QUADS * 2;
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
			capacity = worldQuadCapacity(distance, discrete, available,
				Integer.toUnsignedLong(props.limits().maxStorageBufferRange()));
		}
		if (capacity <= quadAlloc.capacity()) return;
		int usage = VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK12.VK_BUFFER_USAGE_TRANSFER_DST_BIT
			| VK12.VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
		var fresh = createDeviceBuffer((long) capacity * MeshletBaker.BYTES_PER_QUAD, usage, true);
		if (fresh == null) return;
		replaceDeviceBuffer(encoder, quadBuf, fresh);
		quadAlloc.grow(capacity);
	}

	/** Advances the 3-frame ring, reclaims retired section allocations, and shrinks oversized staging rings. */
	void beginFrame(VulkanDevice device, VulkanCommandEncoder encoder) {
		if (firstWorldFrame) {
			firstWorldFrame = false;
			reserveWorldQuads(device, encoder);
		}
		stagingLastUsage[ringSlot] = staging.finishFrame();
		frameCounter++;
		ringSlot = (ringSlot + 1) % RING_FRAMES;
		boolean resetShrink = resetShrinkFrames > 0;
		if (resetShrink) {
			resetShrinkFrames--;
		}

		if (!EphemeraCommon.config().memoryTrimNativeBuffers) {
			stagingIdleSinceNs[ringSlot] = 0L;
		} else {
			GpuBuf cur = stagingRing[ringSlot];
			if (cur != null && cur.byteSize > INITIAL_STAGING_BYTES) {
				// A reset skips only the idle timer: a slot whose last frame still needed the large
				// buffer (e.g. the re-upload burst after a reset) is kept, so it cannot churn.
				if (stagingLastUsage[ringSlot] <= INITIAL_STAGING_BYTES / 2L) {
					long nowNs = System.nanoTime();
					long sinceNs = stagingIdleSinceNs[ringSlot];
					if (sinceNs == 0L) {
						stagingIdleSinceNs[ringSlot] = nowNs;
					}
					if (resetShrink || (sinceNs != 0L && nowNs - sinceNs >= STAGING_SHRINK_IDLE_NS)) {
						long oldBytes = cur.byteSize;
						long oldBuf = cur.buffer;
						long oldAlloc = cur.allocation;
						stagingRing[ringSlot] = createStagingBuffer(INITIAL_STAGING_BYTES);
						stagingIdleSinceNs[ringSlot] = 0L;
						encoder.queueForDestroy(() -> Vma.vmaDestroyBuffer(vma, oldBuf, oldAlloc));
						MemoryPressurePolicy.recordNativeReclaimed(oldBytes - INITIAL_STAGING_BYTES);
					}
				} else {
					stagingIdleSinceNs[ringSlot] = 0L;
				}
			}
		}

		DeferredFreeQueue reclaim = deferRings[frameCounter & (DEFER_FRAMES - 1)];
		for (int i = 0; i < reclaim.count; i++) {
			int slot = reclaim.slots[i];
			if (slot >= 0) {
				pushFreeSlot(slot);
			}
			quadAlloc.free(reclaim.quadHandles[i]);
			meshletAlloc.free(reclaim.meshletHandles[i]);
		}
		reclaim.count = 0;

		// Drain off-thread mesh releases (e.g. worker empty-mesh CompileTask.doTask) into the current
		// defer bucket so they wait the full DEFER_FRAMES frames without ever racing deferRings.
		VulkanMeshSectionHandle offThread;
		while ((offThread = pendingOffThreadFrees.poll()) != null) {
			deferFreeSectionOnRenderThread(offThread);
		}
	}

	/**
	 * Uploads one baked section's quads, relocated meshlets, and 64-byte {@code SectionMeta}
	 * into the persistent device-local arena.
	 */
	VulkanMeshSectionHandle uploadSection(VulkanCommandEncoder encoder, VulkanEncoderBridge bridge,
										  BakedSectionMeshlets baked, float initialVisibility) {
		if (closed) {
			return null;
		}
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

		int slot = freeSlots[--freeSlotCount];
		int quadBase = MeshletSlabAllocator.offsetOf(qHandle);
		int meshletBase = MeshletSlabAllocator.offsetOf(mHandle);

		int quadWordCount = baked.quadWordCount();
		int meshletWordCount = baked.meshletWordCount();
		long quadBytes = (long) quadWordCount * 4L;
		long meshletBytes = (long) meshletWordCount * 4L;
		long totalStage = align16(quadBytes) + align16(meshletBytes) + SECTION_META_BYTES;
		long stageBase = reserveStaging(encoder, totalStage);
		if (stageBase < 0L) {
			pushFreeSlot(slot);
			quadAlloc.free(qHandle);
			meshletAlloc.free(mHandle);
			return null;
		}

		GpuBuf stage = stagingRing[ringSlot];
		long ptr = stage.mappedPtr + stageBase;

		int[] qw = baked.quadWords;
		if (quadWordCount > 0) {
			MemoryUtil.memIntBuffer(ptr, quadWordCount).put(qw, 0, quadWordCount);
		}

		long mStageOff = stageBase + align16(quadBytes);
		long mPtr = stage.mappedPtr + mStageOff;
		int[] mw = baked.meshletWords;
		int slotShift = slot << 10;
		for (int m = 0, off = 0; m < totalMeshlets; m++, off += 4) {
			long dst = mPtr + ((long) off << 2);
			MemoryUtil.memPutInt(dst, mw[off] + quadBase);
			MemoryUtil.memPutInt(dst + 4L, mw[off + 1] | slotShift);
			MemoryUtil.memPutInt(dst + 8L, mw[off + 2]);
			MemoryUtil.memPutInt(dst + 12L, mw[off + 3]);
		}

		long sStageOff = mStageOff + align16(meshletBytes);
		long sPtr = stage.mappedPtr + sStageOff;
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
		MemoryUtil.memPutFloat(sPtr + 44L, 0.0f);
		MemoryUtil.memPutInt(sPtr + 48L, meshletBase);
		MemoryUtil.memPutInt(sPtr + 52L, baked.solidMeshletCount);
		MemoryUtil.memPutInt(sPtr + 56L, meshletBase + baked.solidMeshletCount);
		MemoryUtil.memPutInt(sPtr + 60L, baked.cutoutMeshletCount);

		if (!stage.coherent) {
			Vma.vmaFlushAllocation(vma, stage.allocation, stageBase, totalStage);
		}

		VkCommandBuffer cmd = bridge.ephemera$commandBuffer();
		copyRegion(cmd, stage.buffer, stageBase, quadBuf.buffer, (long) quadBase * MeshletBaker.BYTES_PER_QUAD, quadBytes);
		copyRegion(cmd, stage.buffer, mStageOff, meshletBuf.buffer, (long) meshletBase * MeshletBaker.BYTES_PER_MESHLET, meshletBytes);
		copyRegion(cmd, stage.buffer, sStageOff, sectionMetaBuf.buffer, (long) slot * SECTION_META_BYTES, SECTION_META_BYTES);
		bridge.ephemera$markTransferWrite();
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
		long stageBase = reserveStaging(encoder, bytes);
		if (stageBase < 0L) {
			return;
		}
		GpuBuf stage = stagingRing[ringSlot];
		long ptr = stage.mappedPtr + stageBase;
		for (int i = 0; i < count; i++) {
			MemoryUtil.memPutFloat(ptr + ((long) i << 2), updates.value(i));
		}
		if (!stage.coherent) {
			Vma.vmaFlushAllocation(vma, stage.allocation, stageBase, bytes);
		}
		VkCommandBuffer cmd = bridge.ephemera$commandBuffer();
		for (int off = 0; off < count; off += VIS_COPY_BATCH) {
			int batch = writeVisibilityCopies(copyRegionAddr, stageBase, updates, off);
			VK12.nvkCmdCopyBuffer(cmd, stage.buffer, sectionMetaBuf.buffer, batch, copyRegionAddr);
		}
		bridge.ephemera$markTransferWrite();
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
		deferRings[frameCounter & (DEFER_FRAMES - 1)].add(handle.slot, handle.quadHandle, handle.meshletHandle);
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
		for (DeferredFreeQueue q : deferRings) {
			q.count = 0;
		}
		pendingOffThreadFrees.clear();
		Arrays.fill(ringTasksVersion, 0L);
		Arrays.fill(stagingIdleSinceNs, 0L);
		// Trim idle oversized staging slots as each comes back around the ring (old buffers are destroyed deferred).
		resetShrinkFrames = RING_FRAMES;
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
		destroyRing(stagingRing);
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
		copyRegion(cmd, oldBuf, 0L, grown.buffer, 0L, oldSize);
		// Flush immediately so subsequent section uploads into coalesced free holes (< oldSize)
		// cannot race with the old->grown copy on the same command buffer (WAW transfer hazard).
		bridge.ephemera$markTransferWrite();
		bridge.ephemera$flushBarriers();
	}

	private long reserveStaging(VulkanCommandEncoder encoder, long bytes) {
		long aligned = align16(bytes);
		GpuBuf cur = stagingRing[ringSlot];
		long newSize = staging.replacementBytes(cur.byteSize, aligned);
		if (newSize != 0) {
			GpuBuf bigger = createStagingBuffer(newSize);
			long oldBuf = cur.buffer;
			long oldAlloc = cur.allocation;
			stagingRing[ringSlot] = bigger;
			staging.replaced();
			encoder.queueForDestroy(() -> Vma.vmaDestroyBuffer(vma, oldBuf, oldAlloc));
		}
		return staging.reserve(aligned);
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
