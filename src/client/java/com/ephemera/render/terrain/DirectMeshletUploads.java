package com.ephemera.render.terrain;

import com.ephemera.mixin.client.terrain.RenderSectionUploadInvoker;
import com.ephemera.render.terrain.vulkan.VulkanMeshSectionHandle;
import com.ephemera.render.terrain.vulkan.VulkanMeshTerrainEngine;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.jspecify.annotations.Nullable;

/**
 * SOLID and CUTOUT layers that skipped vanilla's vertex upload and wait for their meshlets.
 *
 * <p>Compile workers add one ticket per layer. The render thread drains them during the terrain
 * upload pass: the first ticket of a section uploads its meshlets, and every ticket then reports
 * its layer uploaded through vanilla's own callbacks, so the section swaps in exactly when all of
 * its layers are ready, as it would with vertex buffers.
 */
public final class DirectMeshletUploads {
	/** Lifecycle hooks, replaceable in tests. */
	interface Sink {
		/** Marks the layer's vertex and index data uploaded; vanilla swaps the mesh in once all are. */
		void uploaded(SectionRenderDispatcher.RenderSection section, CompiledSectionMesh mesh, ChunkSectionLayer layer);

		boolean closed(CompiledSectionMesh mesh);

		/** True when the mesh already has meshlets in the current arena. */
		boolean resident(CompiledSectionMesh mesh);

		/** Uploads the mesh's meshlets; false to retry next frame. */
		boolean upload(CompiledSectionMesh mesh);

		/** True when uploads cannot succeed this frame. */
		boolean unavailable();

		/** Records the copies gathered by this drain. */
		void flush();
	}

	record Ticket(SectionRenderDispatcher.RenderSection section, CompiledSectionMesh mesh, ChunkSectionLayer layer, int epoch) {}

	private static final ConcurrentLinkedQueue<Ticket> QUEUE = new ConcurrentLinkedQueue<>();
	private static final AtomicInteger PENDING = new AtomicInteger();
	private static final ArrayList<Ticket> RETRY = new ArrayList<>();
	private static Sink sink = new EngineSink();
	private static boolean firstUploadLogged;

	private DirectMeshletUploads() {}

	/** Worker thread: the layer was kept only as meshlets. */
	public static void offer(SectionRenderDispatcher.RenderSection section, CompiledSectionMesh mesh,
							 ChunkSectionLayer layer, int epoch) {
		DirectMeshletPolicy.issued();
		QUEUE.add(new Ticket(section, mesh, layer, epoch));
		PENDING.incrementAndGet();
	}

	public static int pending() {
		return Math.max(0, PENDING.get());
	}

	public static boolean hasPending() {
		return !QUEUE.isEmpty();
	}

	/** Ranks waiting meshes alongside their staged vertex and index data. */
	public static void collect(TerrainUploadQueue queue) {
		for (Ticket t : QUEUE) {
			queue.add(t.mesh, 1 << t.layer.ordinal());
		}
	}

	/**
	 * Render thread, under the dispatcher's copy lock. Drains tickets whose mesh {@code queue}
	 * admitted, or all of them when it is null. Returns the layer bits of completed tickets.
	 */
	public static int drain(@Nullable TerrainUploadQueue queue, int policyEpoch) {
		if (QUEUE.isEmpty()) {
			return 0;
		}
		Sink s = sink;
		boolean unavailable = s.unavailable();
		int completed = 0;
		Ticket t;
		while ((t = QUEUE.poll()) != null) {
			if (s.closed(t.mesh)) {
				PENDING.decrementAndGet();
				continue;
			}
			if (t.epoch != policyEpoch) {
				// The policy changed and every section is rebuilt; let this mesh swap in without
				// opaque geometry so nothing waits on it.
				finish(s, t);
				continue;
			}
			if (unavailable || (queue != null && !queue.admitted(t.mesh))) {
				RETRY.add(t);
				continue;
			}
			if (!s.resident(t.mesh) && !s.upload(t.mesh)) {
				if (s.unavailable()) {
					// The engine failed; the next policy update starts a rebuild.
					finish(s, t);
					unavailable = true;
				} else {
					RETRY.add(t);
				}
				continue;
			}
			finish(s, t);
			completed |= 1 << t.layer.ordinal();
		}
		if (!RETRY.isEmpty()) {
			QUEUE.addAll(RETRY);
			RETRY.clear();
		}
		if (completed != 0) {
			s.flush();
			if (!firstUploadLogged) {
				firstUploadLogged = true;
				com.ephemera.EphemeraCommon.LOGGER.info("First meshlet-only terrain section uploaded");
			}
		}
		return completed;
	}

	private static void finish(Sink s, Ticket t) {
		PENDING.decrementAndGet();
		s.uploaded(t.section, t.mesh, t.layer);
	}

	/** Dispatcher disposed: its sections and meshes are gone. */
	public static void clear() {
		RETRY.clear();
		while (QUEUE.poll() != null) {
			PENDING.decrementAndGet();
		}
	}

	static void useSinkForTest(Sink testSink) {
		sink = testSink;
	}

	static void resetForTest() {
		clear();
		sink = new EngineSink();
	}

	private static final class EngineSink implements Sink {
		@Override
		public void uploaded(SectionRenderDispatcher.RenderSection section, CompiledSectionMesh mesh, ChunkSectionLayer layer) {
			RenderSectionUploadInvoker invoker = (RenderSectionUploadInvoker) (Object) section;
			// No index data either: mark it first without the swap check, as vanilla does.
			invoker.ephemera$indexBufferUploadCallback(mesh, layer, true);
			invoker.ephemera$vertexBufferUploadCallback(mesh, layer);
		}

		@Override
		public boolean closed(CompiledSectionMesh mesh) {
			return mesh instanceof SectionMeshRenderCache cache && cache.ephemera$isClosed();
		}

		@Override
		public boolean resident(CompiledSectionMesh mesh) {
			if (!(mesh instanceof SectionMeshRenderCache cache)) {
				return false;
			}
			VulkanMeshSectionHandle h = cache.ephemera$meshHandle();
			return h != null && !h.released && h.arenaEpoch == VulkanMeshTerrainEngine.get().arenaEpoch();
		}

		@Override
		public boolean upload(CompiledSectionMesh mesh) {
			if (!(mesh instanceof SectionMeshRenderCache cache)) {
				return false;
			}
			SectionLayout layout = cache.ephemera$layout();
			if (layout == null || !layout.hasCpuMeshlets()) {
				// Nothing left to upload (should not happen): report the layer so the swap is not stuck.
				return true;
			}
			VulkanMeshSectionHandle h = VulkanMeshTerrainEngine.get().uploadSection(layout, 1.0f);
			if (h == null) {
				return false;
			}
			cache.ephemera$setMeshHandle(h);
			return true;
		}

		@Override
		public boolean unavailable() {
			VulkanMeshTerrainEngine engine = VulkanMeshTerrainEngine.get();
			return engine.isFailed() || !engine.beginUploads();
		}

		@Override
		public void flush() {
			VulkanMeshTerrainEngine.get().flushUploads();
		}
	}
}
