package com.ephemera.render.terrain.vulkan;

import com.ephemera.core.terrain.MeshletBaker;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkBufferCopy;

import java.lang.ref.Reference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class VulkanMeshArenaTest {
	private static final long MIB = 1L << 20;

	@Test
	void releasedSectionsWaitForTheSubmitThatLastReadThem() {
		var frees = new VulkanMeshArena.DeferredFrees();
		var freed = new java.util.ArrayList<Integer>();
		VulkanMeshArena.DeferredFrees.Sink sink = (slot, quad, meshlet) -> freed.add(slot);
		for (int i = 0; i < 200; i++) {
			frees.add(i, i, i, 10 + i / 50);
		}
		assertEquals(0, frees.reclaim(9, sink));
		assertEquals(50, frees.reclaim(10, sink));
		assertEquals(0, frees.reclaim(10, sink));
		frees.add(500, 0, 0, 20);
		assertEquals(150, frees.reclaim(13, sink));
		assertEquals(1, frees.size());
		assertEquals(1, frees.reclaim(Long.MAX_VALUE, sink));
		assertEquals(201, freed.size());
		for (int i = 0; i < 200; i++) {
			assertEquals(i, freed.get(i), "frees keep release order across ring growth");
		}
	}

	@Test
	void gatheredCopiesTrackTheirDestinationSpan() {
		var batch = new VulkanMeshArena.CopyBatch();
		assertEquals(0, batch.dstSpan());
		batch.add(0, 4096, 64);
		batch.add(64, 128, 32);
		batch.add(96, 9000, 0);
		for (int i = 0; i < 300; i++) {
			batch.add(1000 + i, 20_000 + i * 16L, 16);
		}
		assertEquals(302, batch.count());
		assertEquals(128, batch.minDst());
		assertEquals(20_000 + 299 * 16L + 16 - 128, batch.dstSpan());
		assertEquals(4096, batch.dstOffset(0));
		assertEquals(1299, batch.srcOffset(301));
		batch.clear();
		assertEquals(0, batch.count());
		assertEquals(0, batch.dstSpan());
	}

	private static VulkanMeshSectionHandle section(int slot) {
		return new VulkanMeshSectionHandle(1, slot, 0, 0, 1, 1, 0, 0, 0, 0, 0.25f);
	}

	@Test
	void rejectedFrameRetriesFinalVisibilityAndOnlyCommitsAfterUpload() {
		var batch = new MeshVisibilityBatch();
		var handle = section(17);
		batch.add(handle, 1f);
		batch.clear(); // Frame rejected before upload.
		assertEquals(0.25f, handle.lastVisibility);
		batch.add(handle, 0.75f);
		batch.add(handle, 1f);
		assertEquals(1, batch.size());
		assertEquals(1f, batch.value(0));
		batch.uploaded();
		assertEquals(1f, handle.lastVisibility);
		batch.add(handle, 1f);
		assertEquals(0, batch.size());
	}

	@Test
	void visibilitySentinelStaysNegativeOneAfterClearAndUpload() {
		var batch = new MeshVisibilityBatch();
		var fading = section(3);
		var settled = section(9);
		settled.lastVisibility = 1f;
		assertEquals(-1, fading.visibilityIndex);
		assertEquals(-1, settled.visibilityIndex);

		batch.add(fading, 0.5f);
		assertEquals(0, fading.visibilityIndex);
		// Settled section must stay untouched even when another section occupies slot 0.
		batch.add(settled, 1f);
		assertEquals(1, batch.size());
		assertEquals(-1, settled.visibilityIndex);

		batch.clear();
		assertEquals(-1, fading.visibilityIndex);
		assertEquals(0, batch.size());

		batch.add(fading, 0.75f);
		batch.add(fading, 1f);
		assertEquals(1, batch.size());
		assertEquals(0, fading.visibilityIndex);
		assertEquals(1f, batch.value(0));

		batch.uploaded();
		assertEquals(-1, fading.visibilityIndex);
		assertEquals(1f, fading.lastVisibility);
	}

	@Test
	void fallbackVisibilityCopiesReuseScratchAndKeepAbsoluteStagingOffsets() {
		var batch = new MeshVisibilityBatch();
		int capacity = VulkanMeshArena.VIS_COPY_BATCH;
		for (int i = 0; i < capacity + 7; i++) batch.add(section(i * 3 + 2), 1f);
		try (var copies = VkBufferCopy.calloc(capacity)) {
			long base = 1L << 33;
			for (int offset : new int[]{0, capacity}) {
				int n = VulkanMeshArena.writeVisibilityCopies(copies.address(), base, batch, offset);
				assertEquals(offset == 0 ? capacity : 7, n);
				for (int i = 0; i < n; i++) {
					var copy = copies.get(i);
					assertEquals(base + (offset + i) * 4L, copy.srcOffset());
					assertEquals(((offset + i) * 3L + 2) * 64 + 16, copy.dstOffset());
					assertEquals(4, copy.size());
				}
			}
		}
	}

	@Test
	void fadingSectionsWriteOncePerRingSlotWithTheLatestValue() {
		var updates = new VulkanMeshArena.VisibilityUpdates();
		float[] shadow = new float[32768];
		var mapped = ByteBuffer.allocateDirect(shadow.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
		long address = MemoryUtil.memAddress(mapped);
		Arrays.fill(shadow, 1f);
		assertEquals(shadow.length, updates.write(address, shadow));
		for (int frame = 1; frame <= 3; frame++) {
			for (int i = 699; i >= 0; i--) {
				int slot = 16 + i * 40;
				shadow[slot] = frame * 0.25f;
				updates.mark(slot);
			}
		}
		assertEquals(700, updates.write(address, shadow));
		assertEquals(16, updates.first);
		assertEquals(16 + 699 * 40, updates.last);
		assertEquals(0, updates.write(address, shadow));
		for (int i = 0; i < shadow.length; i++) assertEquals(shadow[i], mapped.get(i));
	}

	@Test
	void visibilityOverflowAndResetRefreshTheWholeMappedBuffer() {
		var updates = new VulkanMeshArena.VisibilityUpdates();
		float[] shadow = new float[4096];
		var mapped = ByteBuffer.allocateDirect(shadow.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
		long address = MemoryUtil.memAddress(mapped);
		assertEquals(shadow.length, updates.write(address, shadow));
		for (int i = 0; i < 2049; i++) {
			shadow[i] = 0.5f;
			updates.mark(i);
		}
		assertEquals(shadow.length, updates.write(address, shadow));
		assertEquals(0, updates.first);
		assertEquals(shadow.length - 1, updates.last);
		assertEquals(0.5f, mapped.get(2048));
		updates.mark(4095);
		updates.invalidate();
		assertEquals(16, updates.write(address, new float[16]));
		assertEquals(0f, mapped.get(0));
		updates.mark(4);
		assertEquals(1, updates.write(address, new float[16]));
		assertEquals(4, updates.first);
		assertEquals(4, updates.last);
		Reference.reachabilityFence(mapped);
	}

	private static long bytes(int distance, boolean discrete, long available, long limit) {
		return (long) VulkanMeshArena.worldQuadCapacity(distance, discrete, available, limit, false) * MeshletBaker.BYTES_PER_QUAD;
	}

	@Test
	void firstTurnReservationRespectsBudgetDeviceAndStorageLimit() {
		int quads = (int) (MIB / MeshletBaker.BYTES_PER_QUAD);
		assertEquals(256 * quads, VulkanMeshArena.worldQuadCapacity(16, true, 4096 * MIB, 256 * MIB, true));
		assertEquals(128 * quads, VulkanMeshArena.worldQuadCapacity(19, true, 4096 * MIB, 256 * MIB - 1, true));
		assertEquals(64 * quads, VulkanMeshArena.worldQuadCapacity(16, true, 4096 * MIB - 1, 256 * MIB, true));
		assertEquals(64 * quads, VulkanMeshArena.worldQuadCapacity(16, false, 4096 * MIB, 256 * MIB, true));
		assertEquals(64 * quads, VulkanMeshArena.worldQuadCapacity(15, true, 4096 * MIB, 256 * MIB, true));
	}

	@Test
	void reserveCoversBothGrowthStepsAtHighRenderDistance() {
		assertEquals(256 * MIB, bytes(20, true, 4096 * MIB, 256 * MIB));
		assertEquals(256 * MIB, bytes(32, true, 8192 * MIB, 512 * MIB));
	}

	@Test
	void reserveOneGrowthStepAtTheDefaultWorldDistanceWithHeadroom() {
		assertEquals(128 * MIB, bytes(16, true, 8192 * MIB, 512 * MIB));
		assertEquals(128 * MIB, bytes(19, true, 4096 * MIB, 128 * MIB));
		assertEquals(64 * MIB, bytes(16, true, 4096 * MIB - 1, 512 * MIB));
		assertEquals(64 * MIB, bytes(16, true, 8192 * MIB, 128 * MIB - 1));
		assertEquals(64 * MIB, bytes(16, false, 8192 * MIB, 512 * MIB));
	}

	@Test
	void keepTheSmallPoolWithLimitedMemoryOrShortViews() {
		assertEquals(64 * MIB, bytes(15, true, 8192 * MIB, 512 * MIB));
		assertEquals(64 * MIB, bytes(20, false, 8192 * MIB, 512 * MIB));
		assertEquals(64 * MIB, bytes(20, true, 4096 * MIB - 1, 512 * MIB));
		assertEquals(64 * MIB, bytes(20, true, 8192 * MIB, 128 * MIB));
		assertEquals(64 * MIB, bytes(32, true, 0, 0));
	}
}
