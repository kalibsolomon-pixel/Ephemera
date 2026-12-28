package com.ephemera.render.instancing;

import com.ephemera.core.render.ParticleSnapshotLayout;
import com.ephemera.core.render.ParticleSnapshotState;
import net.minecraft.util.LightCoordsUtil;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Snapshot records, queue order and per-frame runs of the tick-snapshotted particle path. */
final class ParticleGpuSnapshotTest {
	@Test
	void queueOrderKeepsCpuParticlesInPlaceBetweenGpuRecords() {
		ParticleGpuSnapshot snap = new ParticleGpuSnapshot();
		snap.beginBuild(10.5, 64.25, -3.75, 5);
		int slot = snap.layerSlot(null);
		int r0 = snap.addRecord(null, slot, 1, 2, 3, 1.5, 2, 3, 0f, 0f, 0.1f, 0f, 1f, 0f, 1f, -1, 0xF000F0, 0, 0, 0);
		snap.addCpu(null);
		int r1 = snap.addRecord(null, slot, 4, 5, 6, 4, 5, 6.25, 0.5f, 0.75f, 0.2f, 0f, 1f, 0f, 1f, -1, 0xF000F0, 0, 0, 0);
		snap.addCpu(null);
		snap.addCpu(null);
		snap.finishBuild();
		assertEquals(2, snap.recordCount());
		assertEquals(5, snap.orderCount);
		assertArrayEquals(new int[] {r0, -1, r1, -2, -3}, java.util.Arrays.copyOf(snap.order, snap.orderCount));
	}

	@Test
	void recordsStoreAnchorRelativeFloatsAndTerms() {
		ParticleGpuSnapshot snap = new ParticleGpuSnapshot();
		double camX = 29_999_000.7, camY = -60.2, camZ = -12_345_678.9;
		snap.beginBuild(camX, camY, camZ, 1);
		assertEquals(29_999_000.0, snap.anchorX);
		assertEquals(-61.0, snap.anchorY);
		assertEquals(-12_345_679.0, snap.anchorZ);
		int terms = ParticleSnapshotLayout.TERM_FLAME_SIZE | ParticleSnapshotLayout.TERM_FLAME_LIGHT;
		snap.addRecord(null, snap.layerSlot(null), camX + 3.125, camY + 1, camZ - 2, camX + 3.25, camY + 1.125, camZ - 2.5,
			0.25f, 0.5f, 0.15f, 0.1f, 0.2f, 0.3f, 0.4f, 0xCC112233, 0x00C00040, terms, 9, 18);
		long a = snap.recordAddress();
		assertEquals((float) (camX + 3.125 - snap.anchorX), MemoryUtil.memGetFloat(a));
		assertEquals((float) (camZ - 2.5 - snap.anchorZ), MemoryUtil.memGetFloat(a + 24));
		assertTrue(Math.abs(MemoryUtil.memGetFloat(a + 16) - 3.95f) < 1e-4f, "stays small next to the camera");
		assertEquals(0.25f, MemoryUtil.memGetFloat(a + 12));
		assertEquals(0.5f, MemoryUtil.memGetFloat(a + 28));
		assertEquals(0.1f, MemoryUtil.memGetFloat(a + 32));
		assertEquals(0.4f, MemoryUtil.memGetFloat(a + 44));
		assertEquals(0xCC112233, MemoryUtil.memGetInt(a + 48));
		assertEquals(0x00C00040, MemoryUtil.memGetInt(a + 52));
		assertEquals(0.15f, MemoryUtil.memGetFloat(a + 56));
		assertEquals(ParticleSnapshotLayout.packTerms(terms, 9, 18), MemoryUtil.memGetInt(a + 60));
	}

	@Test
	void visibleRecordsBecomeOneContiguousRunPerLayer() {
		ParticleGpuSnapshot snap = new ParticleGpuSnapshot();
		snap.beginBuild(0, 0, 0, 4);
		int layer = snap.layerSlot(null);
		for (int i = 0; i < 4; i++) {
			snap.addRecord(null, layer, i, 0, 0, i, 0, 0, 0f, 0f, 0.1f, 0f, 1f, 0f, 1f, -1, 0, 0, 0, 0);
		}
		snap.finishBuild();
		ParticleGpuFrame.beginFrame();
		long frame = ParticleGpuFrame.frame();
		snap.beginFrameLists();
		snap.markVisible(0);
		snap.markVisible(2);
		snap.markVisible(3);
		ParticleGpuFrame.Run run = ParticleGpuFrame.addRun(snap, null, snap.layerVisible[layer], snap.layerVisibleCount[layer]);
		assertEquals(0, run.start);
		assertEquals(3, run.count);
		assertArrayEquals(new int[] {0, 2, 3}, java.util.Arrays.copyOf(ParticleGpuFrame.visible(), 3));
		// A repeated frame of the same tick culls again from the same snapshot.
		ParticleGpuFrame.beginFrame();
		assertEquals(frame + 1, ParticleGpuFrame.frame());
		assertEquals(0, ParticleGpuFrame.runCount());
		snap.beginFrameLists();
		snap.markVisible(1);
		ParticleGpuFrame.Run again = ParticleGpuFrame.addRun(snap, null, snap.layerVisible[layer], snap.layerVisibleCount[layer]);
		assertEquals(1, again.count);
		assertEquals(1, ParticleGpuFrame.visible()[again.start]);
	}

	@Test
	void directRunsInterleaveCpuAndPreserveOrderEvenWhenLayerSlotsDiffer() {
		ParticleGpuSnapshot snap = new ParticleGpuSnapshot();
		snap.beginBuild(0, 0, 0, 6);
		snap.layerCount = 2;
		for (int i = 0; i < 4; i++) {
			if (i < 2) snap.addCpu(null);
			snap.addRecord(null, 1 - i % 2, i, 0, 0, i, 0, 0, 0, 0, 1, 0, 1, 0, 1, i, 0, 0, 0, 0);
		}
		snap.finishBuild();
		assertEquals(2, snap.gpuLayerCount);
		assertEquals(1, snap.firstGpuLayer[0]);
		assertEquals(1, snap.cpuBeforeLayer[0]);
		assertEquals(2, snap.cpuBeforeLayer[1]);
		ParticleGpuFrame.beginFrame();
		ParticleGpuFrame.Run first = ParticleGpuFrame.addLayer(snap, 1);
		assertTrue(first.direct);
		assertEquals(2, first.start);
		assertEquals(2, first.count);
		assertEquals(0, ParticleGpuFrame.addLayer(snap, 0).start);
		assertEquals(0, ParticleGpuFrame.visibleCount());
		long dst = MemoryUtil.nmemAlloc(4 * ParticleSnapshotLayout.RECORD_BYTES);
		try {
			snap.uploadRecords(dst);
			for (int i = 0; i < 4; i++) {
				int source = new int[] {1, 3, 0, 2}[i];
				assertEquals(source, snap.sourceIndex(i));
				assertEquals(source, MemoryUtil.memGetInt(dst + (long) i * ParticleSnapshotLayout.RECORD_BYTES + 48));
			}
		} finally {
			MemoryUtil.nmemFree(dst);
		}
		snap.beginFrameLists();
		snap.markVisible(2);
		assertEquals(3, snap.layerVisible[1][0], "capped fallback references reordered GPU records");
		ParticleGpuFrame.beginFrame();
	}

	@Test
	void singleGpuLayerAfterMixedBuildUsesQueueOrderEvenInSlotOne() {
		ParticleGpuSnapshot snap = new ParticleGpuSnapshot();
		for (int count : new int[] {4, 256, 0, 130}) {
			boolean mixed = count == 4 || count == 130;
			snap.beginBuild(0, 0, 0, count + 1);
			snap.layerCount = 2;
			snap.layerSize[0] = snap.layerSize[1] = 0;
			for (int i = 0; i < count; i++) {
				if (i == 1) snap.addCpu(null);
				int slot = mixed ? 1 - i % 2 : 1;
				snap.addRecord(null, slot, i, 0, 0, i, 0, 0, 0, 0, 1, 0, 1, 0, 1, i, 0, 0, 0, 0);
			}
			snap.finishBuild();
			assertEquals(count == 0 ? 0 : mixed ? 2 : 1, snap.gpuLayerCount);
			if (count == 0) continue;
			assertEquals(mixed ? count / 2 : 0, snap.layerStart[1]);
			assertEquals(mixed ? count / 2 : count, snap.layerSize[1]);
			snap.beginFrameLists();
			for (int i = 0; i < count; i++) {
				int slot = snap.recordLayer[i];
				snap.markVisible(i);
				int uploaded = snap.layerVisible[slot][snap.layerVisibleCount[slot] - 1];
				assertEquals(mixed ? slot * (count / 2) + i / 2 : i, uploaded);
				assertEquals(i, snap.sourceIndex(uploaded));
			}
		}
	}

	@Test
	void sharedSheetsNeedEnoughRoomForAllGroups() {
		assertTrue(com.ephemera.core.render.SheetCaps.fits(16380, 4, 16384, 16384));
		assertTrue(!com.ephemera.core.render.SheetCaps.fits(16380, 5, 16385, 16384));
		assertTrue(!com.ephemera.core.render.SheetCaps.fits(8000, 1, 17000, 16384));
	}

	@Test
	void invalidationForcesARebuild() {
		ParticleGpuSnapshot snap = new ParticleGpuSnapshot();
		long revision = ParticleGpuSnapshot.revision();
		long generation = ParticleGpuSnapshot.generation();
		snap.state.begin(revision, generation, 0L, true);
		snap.state.begin(revision, generation, 1L, true);
		snap.state.built(revision, generation, 1L);
		assertEquals(ParticleSnapshotState.Mode.REUSE, snap.state.begin(revision, generation, 2L, true));
		ParticleGpuSnapshot.invalidateLight();
		assertEquals(ParticleSnapshotState.Mode.BUILD,
			snap.state.begin(ParticleGpuSnapshot.revision(), ParticleGpuSnapshot.generation(), 3L, true));
		ParticleGpuSnapshot.onTick();
		assertEquals(ParticleSnapshotState.Mode.CPU,
			snap.state.begin(ParticleGpuSnapshot.revision(), ParticleGpuSnapshot.generation(), 4L, true), "tick frame");
	}

	@Test
	void flameLightMatchesVanillaSmoothEmission() {
		int[] bases = {0, 0x00F00000, 0x00A00030, 0x002000E0, 15728880};
		for (int base : bases) {
			for (int age = 0; age <= 22; age += 3) {
				for (float t : new float[] {0f, 0.25f, 0.999f}) {
					float f = (age + t) / 20;
					assertEquals(LightCoordsUtil.addSmoothBlockEmission(base, f), ParticleSnapshotLayout.flameLight(base, age, 20, t),
						"base " + Integer.toHexString(base) + " age " + age + " t " + t);
				}
			}
		}
	}
}
