package com.ephemera.render.terrain;

import com.ephemera.core.terrain.RotatingGridMath.WindowState;
import it.unimi.dsi.fastutil.longs.LongCollection;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.client.renderer.Octree;
import net.minecraft.client.renderer.SectionOcclusionGraph;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongConsumer;

/** Two persistent buffers. Only the render thread publishes, applies mesh changes and consumes events. */
public final class FlatSectionGraph implements AutoCloseable {
	private final SectionOcclusionGraph owner;
	private RotatingSectionStorageFastAccess storage;
	private final LongOpenHashSet workerEmpty = new LongOpenHashSet();
	private final LongOpenHashSet workerLoaded = new LongOpenHashSet();
	private final AtomicBoolean cancel = new AtomicBoolean();
	private final Thread worker;
	private final LongConsumer resume = this::resume;
	private FlatGraphBuffer front, back;
	private boolean running, ready, closed;
	private Throwable failure;
	private long generation;

	public FlatSectionGraph(SectionOcclusionGraph owner, RotatingSectionStorageFastAccess storage) {
		this.owner = owner;
		this.storage = storage;
		front = new FlatGraphBuffer(storage);
		back = new FlatGraphBuffer(storage);
		worker = new Thread(this::work, "Ephemera-Occlusion");
		worker.setDaemon(true);
		worker.setPriority(Thread.NORM_PRIORITY);
		worker.start();
		TerrainTopology.bumpExpectedChunks();
	}

	public LongCollection expectedChunks() { return front.expected; }
	public long generation() { return generation; }

	public void append(Frustum offset, List<RenderSection> visible, List<RenderSection> nearby) {
		ClusterVisibility.append(front, offset, visible, nearby);
	}

	/** The caller owns the guard frustum, list and invalidation key (graph identity + generation). */
	public void appendMeshCandidates(@Nullable Frustum guard, List<RenderSection> out) {
		ClusterVisibility.append(front, guard, out, null);
	}

	public synchronized void schedule(RenderSection section) {
		if (closed) return;
		front.schedule(section);
		if (running || ready) back.schedule(section);
	}

	private void resume(long chunk) {
		front.resume(chunk, owner);
	}

	/** Return the outstanding vanilla invalidation bit. Never block on an in-flight search. */
	public boolean update(CameraRenderState camera, boolean rebuild, LongSet loadedExpected,
			LongOpenHashSet empty, LongOpenHashSet loaded, AtomicBoolean needsFrustumUpdate) {
		WindowState window = storage.ephemera$window();
		if (window == null) return true;
		boolean published = false;
		synchronized (this) {
			if (failure != null) throw new IllegalStateException("Visibility worker failed", failure);
			if (ready) {
				ready = false;
				if (back.window == window && back.cy == (camera.blockPos.getY() >> 4)) {
					FlatGraphBuffer old = front;
					front = back;
					back = old;
					published = true;
				} else {
					rebuild = true;
				}
			}
			if (!running && (rebuild || front.window != window)) {
				back.prepare(window, camera);
				copy(empty, workerEmpty);
				copy(loaded, workerLoaded);
				running = true;
				notifyAll();
				rebuild = false;
			}
		}
		if (published) {
			front.applyEmpty(empty);
			// A previously unexpected column can finish loading while the worker owns the back buffer.
			if (!front.expected.isEmpty()) loaded.forEach(resume);
			TerrainTopology.bumpExpectedChunks();
			needsFrustumUpdate.set(true);
			generation++;
		}
		if (front.window == null) return rebuild;
		int waiting = front.expected.size();
		if (!loadedExpected.isEmpty()) loadedExpected.forEach(resume);
		boolean propagate;
		synchronized (this) {
			propagate = front.drainEvents();
		}
		if (waiting != front.expected.size()) TerrainTopology.bumpExpectedChunks();
		if (propagate) {
			int before = front.visibleCount;
			waiting = front.expected.size();
			front.setCamera(camera);
			front.expand(empty, loaded);
			front.applyEmpty(empty);
			if (before != front.visibleCount) {
				needsFrustumUpdate.set(true);
				generation++;
			}
			if (waiting != front.expected.size()) TerrainTopology.bumpExpectedChunks();
		}
		return rebuild;
	}

	private static void copy(LongOpenHashSet source, LongOpenHashSet target) {
		if (!ReusableLongSetCopy.copyInto(source, target)) {
			target.clear();
			target.addAll(source);
		}
	}

	private void work() {
		try {
			for (;;) {
				synchronized (this) {
					while (!running && !closed) wait();
					if (closed) return;
				}
				boolean completed = back.rebuild(workerEmpty, workerLoaded, cancel);
				synchronized (this) {
					if (completed && !cancel.get() && !closed) {
						ready = true;
					}
					running = false;
					notifyAll();
				}
			}
		} catch (Throwable error) {
			synchronized (this) {
				failure = error;
				running = false;
				notifyAll();
			}
		}
	}

	/**
	 * Phase 1 of reset (before vanilla {@code waitAndReset} runs): cooperatively cancels any
	 * in-flight occlusion BFS and waits for the worker to park cleanly. Returns {@code false} if
	 * the worker is closed or dead so the caller can close and replace the graph.
	 */
	public boolean cancelForReset() {
		boolean interrupted = false;
		synchronized (this) {
			if (closed || failure != null || !worker.isAlive()) {
				return false;
			}
			cancel.set(true);
			while (running) {
				try {
					wait();
				} catch (InterruptedException ignored) {
					interrupted = true;
				}
			}
			if (closed || failure != null || !worker.isAlive()) {
				if (interrupted) Thread.currentThread().interrupt();
				return false;
			}
			ready = false;
			workerEmpty.clear();
			workerLoaded.clear();
		}
		if (interrupted) Thread.currentThread().interrupt();
		return true;
	}

	/**
	 * Phase 2 of reset (after vanilla {@code waitAndReset} succeeds): rebinds buffers to
	 * {@code nextStorage}, reusing primitive arrays when grid dimensions match, and bumps
	 * {@link #generation()} to invalidate downstream visibility caches.
	 */
	public boolean finishReset(RotatingSectionStorageFastAccess nextStorage) {
		synchronized (this) {
			if (closed || failure != null || !worker.isAlive() || running) {
				return false;
			}
			cancel.set(false);
			storage = nextStorage;
			if (front.matchesShape(nextStorage) && back.matchesShape(nextStorage)) {
				front.rebind(nextStorage);
				back.rebind(nextStorage);
			} else {
				front = new FlatGraphBuffer(nextStorage);
				back = new FlatGraphBuffer(nextStorage);
			}
			generation++;
		}
		TerrainTopology.bumpExpectedChunks();
		return true;
	}

	/** Convenience one-step reset combining {@link #cancelForReset()} and {@link #finishReset}. */
	public boolean tryReset(RotatingSectionStorageFastAccess nextStorage) {
		return cancelForReset() && finishReset(nextStorage);
	}

	/** Package-private diagnostic accessor for reset/reuse tests. */
	Thread workerThreadForTest() { return worker; }

	/** Package-private diagnostic accessor for buffer-reuse tests. */
	FlatGraphBuffer frontBufferForTest() { return front; }

	@Override
	public void close() {
		synchronized (this) {
			cancel.set(true);
			closed = true;
			notifyAll();
		}
		boolean interrupted = false;
		while (worker.isAlive()) {
			try {
				worker.join();
			} catch (InterruptedException ignored) {
				interrupted = true;
			}
		}
		synchronized (this) {
			front.detachValues();
			back.detachValues();
			storage = null;
			workerEmpty.clear();
			workerLoaded.clear();
		}
		if (interrupted) Thread.currentThread().interrupt();
		TerrainTopology.bumpExpectedChunks();
	}

	/** Materialize vanilla objects only when a debug renderer explicitly asks for them. */
	public Octree debugTree() {
		Octree tree = new Octree(SectionPos.of(front.cx, front.cy, front.cz), front.radius, front.height, front.minY << 4);
		for (int c = 0; c < front.order.size(); c++) {
			for (long mask = front.occupied[c]; mask != 0; mask &= mask - 1) {
				int slot = front.order.slots[(c << 6) + Long.numberOfTrailingZeros(mask)];
				RenderSection section = front.section(slot);
				if (front.nodes[slot] == section.getSectionNode()) tree.add(section);
			}
		}
		return tree;
	}

	public SectionOcclusionGraph.@Nullable Node debugNode(RenderSection section) {
		if (section == null) return null;
		int slot = section.index;
		if (slot < 0 || slot >= front.nodes.length || !front.bfs.seen(slot) || front.nodes[slot] != section.getSectionNode()) return null;
		try {
			var node = DebugNode.CONSTRUCTOR.newInstance(section, null, front.bfs.step(slot));
			DebugNode.SOURCES.setByte(node, (byte) front.bfs.incoming(slot));
			DebugNode.PATH.setByte(node, (byte) front.bfs.path(slot));
			return node;
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}

	private static final class DebugNode {
		static final Constructor<SectionOcclusionGraph.Node> CONSTRUCTOR;
		static final Field SOURCES, PATH;
		static {
			try {
				Class<SectionOcclusionGraph.Node> type = SectionOcclusionGraph.Node.class;
				CONSTRUCTOR = type.getDeclaredConstructor(RenderSection.class, Direction.class, int.class);
				SOURCES = type.getDeclaredField("sourceDirections");
				PATH = type.getDeclaredField("directions");
				CONSTRUCTOR.setAccessible(true);
				SOURCES.setAccessible(true);
				PATH.setAccessible(true);
			} catch (ReflectiveOperationException e) {
				throw new IllegalStateException(e);
			}
		}
	}
}
