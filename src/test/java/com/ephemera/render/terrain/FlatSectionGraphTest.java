package com.ephemera.render.terrain;

import com.ephemera.core.terrain.FlatVisibilityMath;
import com.ephemera.core.terrain.RotatingGridMath.WindowState;
import com.ephemera.mixin.client.particle.FrustumAccessor;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.SharedConstants;
import net.minecraft.client.RotatingSectionStorage;
import net.minecraft.client.renderer.Octree;
import net.minecraft.client.renderer.SectionOcclusionGraph;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.*;

final class FlatSectionGraphTest {
	private static SectionRenderDispatcher dispatcher;

	@BeforeAll
	static void bootstrap() throws Exception {
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
		// The outer dispatcher ordinarily creates GPU buffers. The sections below only need its identity.
		var field = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
		field.setAccessible(true);
		Object unsafe = field.get(null);
		dispatcher = (SectionRenderDispatcher) unsafe.getClass().getMethod("allocateInstance", Class.class)
			.invoke(unsafe, SectionRenderDispatcher.class);
	}

	private static final class Grid implements RotatingSectionStorageFastAccess {
		final WindowState window = new WindowState(-4, -4, 5, 5);
		final RenderSection[] sections = new RenderSection[9 * 9 * 8];
		final LongOpenHashSet loaded = new LongOpenHashSet();

		Grid() {
			for (int z = -4; z <= 4; z++) for (int x = -4; x <= 4; x++) {
				loaded.add(ChunkPos.pack(x, z));
				for (int y = -4; y < 4; y++) {
					int slot = FlatVisibilityMath.slot(x, y, z, 9, 8, -4, window);
					sections[slot] = dispatcher.new RenderSection(slot, SectionPos.asLong(x, y, z)) {
						@Override public void reset() {} // no GPU mesh to release
					};
					sections[slot].sectionMesh.set(CompiledSectionMesh.EMPTY);
				}
			}
		}

		public RotatingSectionStorage.Value[] ephemera$values() { return sections; }
		public WindowState ephemera$window() { return window; }
		public int ephemera$gridXZ() { return 9; }
		public int ephemera$gridY() { return 8; }
		public int ephemera$minY() { return -4; }
	}

	private static CameraRenderState camera(boolean smart) {
		var state = new CameraRenderState();
		state.blockPos = new BlockPos(7, 8, 9);
		state.pos = new Vec3(7.5, 8.5, 9.25);
		state.smartCull = smart;
		return state;
	}

	private static final class Cut extends Frustum implements FrustumAccessor {
		private final int limit;
		int leafTests;
		Cut(int limit) { super(new Matrix4f(), new Matrix4f()); this.limit = limit; }
		@Override public int ephemera$cube(double x, double y, double z, double x1, double y1, double z1) {
			return x >= limit ? 0 : x1 <= limit ? -2 : -1;
		}
		@Override public int cubeInFrustum(BoundingBox box) {
			return ephemera$cube(box.minX(), 0, 0, box.maxX() + 1, 0, 0);
		}
		@Override public boolean isVisible(AABB box) { leafTests++; return box.minX < limit; }
	}

	@Test
	void clusterRejectAcceptAndIntersectionMatchVanillaOrderNearbyAndDigests() {
		Grid grid = new Grid();
		Octree vanilla = new Octree(SectionPos.of(0, 0, 0), 4, 8, -64);
		LongOpenHashSet empty = new LongOpenHashSet();
		for (RenderSection section : grid.sections) {
			long node = section.getSectionNode();
			if ((section.index % 7) == 0) empty.add(node);
			else if (ChunkTrackingView.isInViewDistance(0, 0, 4, SectionPos.x(node), SectionPos.z(node))) vanilla.add(section);
		}
		FlatGraphBuffer flat = new FlatGraphBuffer(grid);
		flat.prepare(grid.window, camera(false));
		flat.rebuild(empty, grid.loaded);
		long oldFirst = TerrainTopology.visibleSectionsDigest1, oldSecond = TerrainTopology.visibleSectionsDigest2;
		int oldSize = TerrainTopology.visibleSectionsDigestSize;
		try {
			for (int limit : new int[]{-100, -17, 0, 27, 1000}) {
				Cut cut = new Cut(limit);
				var expected = new ArrayList<RenderSection>();
				var close = new ArrayList<RenderSection>();
				vanilla.visitNodes((node, inside, depth, near) -> {
					if (node.getSection() != null) {
						expected.add(node.getSection());
						if (near) close.add(node.getSection());
					}
				}, cut, 32);
				cut.leafTests = 0;
				var visible = new ArrayList<RenderSection>();
				var nearby = new ArrayList<RenderSection>();
				TerrainTopology.visibleSectionsDigest1 = TerrainTopology.visibleSectionsDigest2 = 0;
				TerrainTopology.visibleSectionsDigestSize = 0;
				ClusterVisibility.append(flat, cut, visible, nearby);
				assertEquals(expected, visible);
				assertEquals(close, nearby);
				assertEquals(visible.size(), TerrainTopology.visibleSectionsDigestSize);
				if (limit == -100 || limit == 1000) assertEquals(0, cut.leafTests);
				long a = 0, b = 0;
				for (RenderSection section : visible) {
					a = a * 0x9E3779B97F4A7C15L + section.getSectionNode();
					b = (b ^ Long.rotateLeft(section.getSectionNode(), 31)) * 0xFF51AFD7ED558CCDL;
				}
				ClusterVisibility.append(flat, null, new ArrayList<>(), null);
				assertEquals(a, TerrainTopology.visibleSectionsDigest1);
				assertEquals(b, TerrainTopology.visibleSectionsDigest2);
				assertEquals(visible.size(), TerrainTopology.visibleSectionsDigestSize);
			}
		} finally {
			TerrainTopology.visibleSectionsDigest1 = oldFirst;
			TerrainTopology.visibleSectionsDigest2 = oldSecond;
			TerrainTopology.visibleSectionsDigestSize = oldSize;
		}
	}

	@Test
	void smartCullStopsAtUncompiledFacesAndSkipsRecycledSlots() {
		Grid grid = new Grid();
		for (RenderSection section : grid.sections) section.sectionMesh.set(CompiledSectionMesh.UNCOMPILED);
		var flat = new FlatGraphBuffer(grid);
		flat.prepare(grid.window, camera(true));
		flat.rebuild(new LongOpenHashSet(), grid.loaded);
		assertEquals(7, flat.visibleCount);
		grid.sections[FlatVisibilityMath.slot(0, 0, 0, 9, 8, -4, grid.window)].setSectionNode(SectionPos.asLong(9, 0, 0));
		var out = new ArrayList<RenderSection>();
		ClusterVisibility.append(flat, null, out, null);
		assertEquals(6, out.size());
	}

	@Test
	@Timeout(10)
	void publishesAndResumesMissingColumnViaOwnerAndClosesWorker() {
		Grid grid = new Grid();
		long missing = ChunkPos.pack(0, 0);
		grid.loaded.remove(missing);
		class Owner extends SectionOcclusionGraph {
			FlatSectionGraph graph;
			int resumes;
			@Override public void schedulePropagationFrom(RenderSection section) { resumes++; graph.schedule(section); }
		}
		Owner owner = new Owner();
		var camera = camera(true);
		var frustum = new AtomicBoolean();
		var none = new LongOpenHashSet();
		try (FlatSectionGraph graph = new FlatSectionGraph(owner, grid)) {
			owner.graph = graph;
			boolean rebuild = true;
			long deadline = System.nanoTime() + 5_000_000_000L;
			do {
				rebuild = graph.update(camera, rebuild, none, none, grid.loaded, frustum);
				LockSupport.parkNanos(100_000);
			} while (graph.generation() == 0 && System.nanoTime() < deadline);
			assertTrue(frustum.getAndSet(false));
			assertTrue(graph.expectedChunks().contains(missing));
			long epoch = TerrainTopology.expectedChunksEpoch();
			grid.loaded.add(missing);
			graph.update(camera, false, LongOpenHashSet.of(missing), none, grid.loaded, frustum);
			assertEquals(1, owner.resumes);
			assertTrue(graph.expectedChunks().isEmpty());
			assertTrue(TerrainTopology.expectedChunksEpoch() > epoch);
			assertTrue(frustum.get());
			var all = new ArrayList<RenderSection>();
			graph.appendMeshCandidates(null, all);
			assertTrue(all.size() > 100);
			assertNotNull(graph.debugTree());
			assertEquals(0, graph.debugNode(all.getFirst()).step);
		}
	}

	@Test @Timeout(10)
	void paddedRotationReusesTasksAndNeverChangesExactVisibilityOrDigest() {
		Grid grid = new Grid();
		var none = new LongOpenHashSet();
		var camera = camera(true);
		try (var graph = new FlatSectionGraph(new SectionOcclusionGraph(), grid)) {
			boolean rebuild = true;
			long deadline = System.nanoTime() + 5_000_000_000L;
			do {
				rebuild = graph.update(camera, rebuild, none, none, grid.loaded, new AtomicBoolean());
				LockSupport.parkNanos(100_000);
			} while (graph.generation() == 0 && System.nanoTime() < deadline);
			var all = new ArrayList<RenderSection>();
			graph.appendMeshCandidates(null, all);
			assertFalse(all.isEmpty());
			var guard = new MeshCandidateSet();
			var view = new Matrix4f();
			var projection = new Matrix4f().perspective(1.2f, 1.6f, 0.05f, 512f, true);
			long digest = TerrainTopology.visibleSectionsDigest1;
			int size = TerrainTopology.visibleSectionsDigestSize;
			Object[] exact = {all.getFirst()};
			assertFalse(guard.reuse(graph, exact, 1, 11, 1, 2, view, projection, 8, 8, 8));
			assertTrue(guard.sections.contains(exact[0]));
			guard.publish();
			Object[] rotated = {guard.sections.getLast(), guard.sections.getFirst()};
			assertTrue(guard.reuse(graph, rotated, 2, 11, 1, 2, view.rotateY(0.05f), projection, 8, 8, 8));
			guard.invalidate();
			assertFalse(guard.reuse(graph, rotated, 2, 11, 1, 2, view, projection, 8, 8, 8));
			guard.publish();
			assertFalse(guard.reuse(graph, exact, 1, 12, 1, 2, view, projection, 8, 8, 8));
			guard.publish();
			assertFalse(guard.reuse(graph, exact, 1, 12, 1, 3, view, projection, 8, 8, 8));
			assertEquals(digest, TerrainTopology.visibleSectionsDigest1);
			assertEquals(size, TerrainTopology.visibleSectionsDigestSize);
			assertArrayEquals(new Object[]{all.getFirst()}, exact);
			guard.clear();
			assertTrue(guard.sections.isEmpty());
		}
	}

	@Test void translucentReplayRetainsOrderBaseAndInstanceAndObservesUpdatedIndices() {
		var draws = new TranslucentSources();
		var state = new SectionDrawState(3);
		for (int i = 0; i < 512; i++) draws.add(state, i, i * 2, i * 3);
		state.firstIndices[2] = 91;
		for (int i = 0; i < draws.count; i++) {
			assertEquals(i, draws.uniforms[i]);
			assertEquals(i * 2, draws.bases[i]);
			assertEquals(i * 3, draws.instances[i]);
			assertEquals(91, draws.states[i].firstIndices[2]);
		}
		draws.clear();
		assertEquals(0, draws.count);
		assertNull(draws.states[511]);
	}

	@Test
	@Timeout(10)
	void resetCancelsCooperativelyReusesBuffersAndSingleWorkerAcrossFiftyResets() {
		Grid first = new Grid();
		var none = new LongOpenHashSet();
		var camera = camera(false);
		var frustum = new AtomicBoolean();
		try (var graph = new FlatSectionGraph(new SectionOcclusionGraph(), first)) {
			Thread worker = graph.workerThreadForTest();
			FlatGraphBuffer initialFront = graph.frontBufferForTest();

			// Trigger an async rebuild and reset 50 times across fresh storage instances of identical shape.
			for (int i = 0; i < 50; i++) {
				Grid next = new Grid();
				graph.update(camera, true, none, none, first.loaded, frustum);
				long genBefore = graph.generation();
				assertTrue(graph.tryReset(next), "tryReset should reuse live worker on iteration " + i);
				assertSame(worker, graph.workerThreadForTest(), "worker thread must be reused across resets");
				assertTrue(graph.generation() > genBefore, "reset must bump generation for downstream caches");
				// After reset before rebuild, no stale sections from the previous world may be emitted.
				var beforePublish = new ArrayList<RenderSection>();
				graph.appendMeshCandidates(null, beforePublish);
				assertTrue(beforePublish.isEmpty(), "reset must clear visible occupancy immediately");
				first = next;
			}
			// Buffer identity should still be one of the original two persistent buffers (never reallocated on matching shape).
			assertSame(initialFront, graph.frontBufferForTest(), "same-shape reset should reuse front buffer in place");

			// Confirm the reused worker still publishes cleanly after 50 resets.
			long genAfterResets = graph.generation();
			boolean rebuild = true;
			long deadline = System.nanoTime() + 5_000_000_000L;
			do {
				rebuild = graph.update(camera, rebuild, none, none, first.loaded, frustum);
				LockSupport.parkNanos(100_000);
			} while (graph.generation() == genAfterResets && System.nanoTime() < deadline);
			assertTrue(graph.generation() > genAfterResets, "reused worker must publish after resets");
			var visible = new ArrayList<RenderSection>();
			graph.appendMeshCandidates(null, visible);
			assertTrue(visible.size() > 100);
		}
	}

	@Test
	void cooperativeCancelStopsExpandEarlyAndGuardsDebugNodeBounds() {
		Grid grid = new Grid();
		var flat = new FlatGraphBuffer(grid);
		flat.prepare(grid.window, camera(false));
		var cancel = new AtomicBoolean(true);
		assertFalse(flat.rebuild(new LongOpenHashSet(), grid.loaded, cancel));
		assertEquals(0, flat.visibleCount);

		// Verify split two-phase reset (cancelForReset -> finishReset) and out-of-range debugNode guard.
		try (var graph = new FlatSectionGraph(new SectionOcclusionGraph(), grid)) {
			assertTrue(graph.cancelForReset());
			assertTrue(graph.finishReset(new Grid()));
			var outOfRange = dispatcher.new RenderSection(999_999, SectionPos.asLong(0, 0, 0)) {
				@Override public void reset() {}
			};
			assertNull(graph.debugNode(outOfRange));
			assertNull(graph.debugNode(null));
		}
	}
}
