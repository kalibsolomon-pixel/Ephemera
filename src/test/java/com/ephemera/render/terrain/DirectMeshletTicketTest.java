package com.ephemera.render.terrain;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import static org.junit.jupiter.api.Assertions.*;

/** Meshlet-only layer tickets: one upload per mesh, one callback per layer, clean epoch fallback. */
final class DirectMeshletTicketTest {
	private static final Unsafe UNSAFE = unsafe();

	private final FakeSink sink = new FakeSink();

	@AfterEach
	void reset() {
		DirectMeshletUploads.resetForTest();
	}

	@Test
	void firstLayerUploadsAndEveryLayerReportsOnce() {
		DirectMeshletUploads.useSinkForTest(sink);
		CompiledSectionMesh mesh = mesh();
		DirectMeshletUploads.offer(null, mesh, ChunkSectionLayer.SOLID, 7);
		DirectMeshletUploads.offer(null, mesh, ChunkSectionLayer.CUTOUT, 7);
		int done = DirectMeshletUploads.drain(null, 7);
		assertEquals(0b11, done);
		assertEquals(1, sink.uploads, "both layers share one meshlet upload");
		assertEquals(List.of(ChunkSectionLayer.SOLID, ChunkSectionLayer.CUTOUT), sink.reported);
		assertEquals(0, DirectMeshletUploads.pending());
		assertEquals(1, sink.flushes);
		assertEquals(0, DirectMeshletUploads.drain(null, 7), "nothing runs twice");
		assertEquals(2, sink.reported.size());
	}

	@Test
	void fullArenaRetriesWithoutReportingTheLayer() {
		DirectMeshletUploads.useSinkForTest(sink);
		CompiledSectionMesh mesh = mesh();
		sink.arenaFull = true;
		DirectMeshletUploads.offer(null, mesh, ChunkSectionLayer.SOLID, 1);
		assertEquals(0, DirectMeshletUploads.drain(null, 1));
		assertEquals(0, DirectMeshletUploads.drain(null, 1));
		assertTrue(sink.reported.isEmpty(), "the mesh must not swap in without its meshlets");
		assertEquals(1, DirectMeshletUploads.pending());
		sink.arenaFull = false;
		assertEquals(1, DirectMeshletUploads.drain(null, 1));
		assertEquals(List.of(ChunkSectionLayer.SOLID), sink.reported);
	}

	@Test
	void staleEpochSwapsTheMeshInWithoutUploadingSoNothingWaits() {
		DirectMeshletUploads.useSinkForTest(sink);
		CompiledSectionMesh mesh = mesh();
		DirectMeshletUploads.offer(null, mesh, ChunkSectionLayer.SOLID, 3);
		assertEquals(0, DirectMeshletUploads.drain(null, 4), "a stale ticket is not an upload");
		assertEquals(0, sink.uploads);
		assertEquals(List.of(ChunkSectionLayer.SOLID), sink.reported);
		assertEquals(0, DirectMeshletUploads.pending());
	}

	@Test
	void closedMeshIsDroppedSilently() {
		DirectMeshletUploads.useSinkForTest(sink);
		CompiledSectionMesh mesh = mesh();
		sink.closed.add(mesh);
		DirectMeshletUploads.offer(null, mesh, ChunkSectionLayer.CUTOUT, 1);
		assertEquals(0, DirectMeshletUploads.drain(null, 1));
		assertTrue(sink.reported.isEmpty());
		assertEquals(0, DirectMeshletUploads.pending());
	}

	@Test
	void failedEngineReleasesTicketsAndUnavailableFrameKeepsThem() {
		DirectMeshletUploads.useSinkForTest(sink);
		CompiledSectionMesh a = mesh();
		CompiledSectionMesh b = mesh();
		sink.unavailable = true;
		DirectMeshletUploads.offer(null, a, ChunkSectionLayer.SOLID, 1);
		assertEquals(0, DirectMeshletUploads.drain(null, 1));
		assertEquals(1, DirectMeshletUploads.pending(), "kept for a frame that can upload");
		sink.unavailable = false;
		sink.failOnUpload = true;
		DirectMeshletUploads.offer(null, b, ChunkSectionLayer.SOLID, 1);
		DirectMeshletUploads.drain(null, 1);
		assertEquals(1, sink.reported.size(), "the failed upload's mesh swaps in");
		assertEquals(1, DirectMeshletUploads.pending(), "the rest wait for the policy's new epoch");
		DirectMeshletUploads.drain(null, 2);
		assertEquals(0, DirectMeshletUploads.pending(), "an engine failure must not leave meshes waiting");
		assertEquals(2, sink.reported.size());
	}

	@Test
	void onlyAdmittedMeshesDrainUnderABudget() {
		DirectMeshletUploads.useSinkForTest(sink);
		CompiledSectionMesh near = mesh();
		CompiledSectionMesh far = mesh();
		DirectMeshletUploads.offer(null, near, ChunkSectionLayer.SOLID, 1);
		DirectMeshletUploads.offer(null, far, ChunkSectionLayer.SOLID, 1);
		TerrainUploadQueue queue = new TerrainUploadQueue();
		DirectMeshletUploads.collect(queue);
		queue.pick(1, 0L, 0, 0, 0, 0, 0, 1, 0, 0, 0);
		assertEquals(1 << ChunkSectionLayer.SOLID.ordinal(), DirectMeshletUploads.drain(queue, 1));
		assertEquals(1, sink.uploads);
		assertEquals(1, DirectMeshletUploads.pending());
		queue.finish(1);
		assertEquals(1, DirectMeshletUploads.drain(null, 1));
		assertEquals(0, DirectMeshletUploads.pending());
	}

	@Test
	void leavingAnEpochWithMeshletOnlySectionsRebuildsOnce() {
		int flip = DirectMeshletPolicy.decide(true, false, false, true);
		assertEquals(DirectMeshletPolicy.NEW_EPOCH | DirectMeshletPolicy.REBUILD, flip);
		assertEquals(DirectMeshletPolicy.NEW_EPOCH, DirectMeshletPolicy.decide(true, false, false, false),
			"nothing was built as meshlets only");
		assertEquals(DirectMeshletPolicy.NEW_EPOCH, DirectMeshletPolicy.decide(false, true, false, false),
			"turning on keeps existing indexed sections");
		assertEquals(DirectMeshletPolicy.NEW_EPOCH | DirectMeshletPolicy.REBUILD, DirectMeshletPolicy.decide(true, true, true, true),
			"a replaced arena loses resident meshlets");
		assertEquals(0, DirectMeshletPolicy.decide(true, true, false, true));
		assertEquals(0, DirectMeshletPolicy.decide(false, false, true, true));
	}

	@Test
	void clearDropsQueuedTicketsAndLeavesPendingZeroForNextOffer() {
		DirectMeshletUploads.useSinkForTest(sink);
		CompiledSectionMesh stale = mesh();
		CompiledSectionMesh live = mesh();
		DirectMeshletUploads.offer(null, stale, ChunkSectionLayer.SOLID, 1);
		assertTrue(DirectMeshletUploads.hasPending());
		DirectMeshletUploads.clear();
		assertFalse(DirectMeshletUploads.hasPending());
		assertEquals(0, DirectMeshletUploads.pending());
		DirectMeshletUploads.offer(null, live, ChunkSectionLayer.SOLID, 2);
		assertTrue(DirectMeshletUploads.hasPending());
		assertEquals(1, DirectMeshletUploads.pending());
		assertEquals(1 << ChunkSectionLayer.SOLID.ordinal(), DirectMeshletUploads.drain(null, 2));
		assertEquals(1, sink.uploads);
		assertEquals(0, DirectMeshletUploads.pending());
		assertFalse(DirectMeshletUploads.hasPending());
	}

	private static CompiledSectionMesh mesh() {
		try {
			return (CompiledSectionMesh) UNSAFE.allocateInstance(CompiledSectionMesh.class);
		} catch (InstantiationException e) {
			throw new AssertionError(e);
		}
	}

	private static Unsafe unsafe() {
		try {
			Field f = Unsafe.class.getDeclaredField("theUnsafe");
			f.setAccessible(true);
			return (Unsafe) f.get(null);
		} catch (ReflectiveOperationException e) {
			throw new AssertionError(e);
		}
	}

	private static final class FakeSink implements DirectMeshletUploads.Sink {
		final List<ChunkSectionLayer> reported = new ArrayList<>();
		final Set<CompiledSectionMesh> resident = new HashSet<>();
		final Set<CompiledSectionMesh> closed = new HashSet<>();
		int uploads;
		int flushes;
		boolean arenaFull;
		boolean unavailable;
		boolean failOnUpload;

		@Override
		public void uploaded(SectionRenderDispatcher.RenderSection section, CompiledSectionMesh mesh, ChunkSectionLayer layer) {
			reported.add(layer);
		}

		@Override
		public boolean closed(CompiledSectionMesh mesh) {
			return closed.contains(mesh);
		}

		@Override
		public boolean resident(CompiledSectionMesh mesh) {
			return resident.contains(mesh);
		}

		@Override
		public boolean upload(CompiledSectionMesh mesh) {
			if (failOnUpload) {
				unavailable = true;
				return false;
			}
			if (arenaFull) {
				return false;
			}
			uploads++;
			resident.add(mesh);
			return true;
		}

		@Override
		public boolean unavailable() {
			return unavailable;
		}

		@Override
		public void flush() {
			flushes++;
		}
	}
}
