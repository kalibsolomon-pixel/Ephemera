package com.ephemera.render.terrain;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.Arrays;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.client.renderer.culling.Frustum;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

/**
 * Render-thread guard for task-shader terrain only. The task shader tests the live camera and fog.
 * Exact-list containment, including recycled slots, is checked before reusing any GPU task.
 */
final class MeshCandidateSet {
	final ObjectArrayList<RenderSection> sections = new ObjectArrayList<>();
	private RenderSection[] owners = new RenderSection[0];
	private long[] nodes = new long[0];
	private int[] stamps = new int[0];
	private int stamp;
	private FlatSectionGraph graph;
	private final Matrix4f paddedProjection = new Matrix4f();
	private Frustum guard;
	private long generation, topology;
	private int epoch, arena;
	private boolean published;

	private static FlatSectionGraph current() {
		var renderer = Minecraft.getInstance().levelRenderer;
		return renderer != null && (Object) renderer.sectionOcclusionGraph() instanceof FlatGraphAccess access
			? access.ephemera$flatGraph() : null;
	}

	boolean graphChanged() {
		return graph != null && (graph != current() || generation != graph.generation());
	}

	void invalidate() { published = false; }
	void publish() { published = graph != null; }

	void clear() {
		published = false;
		graph = null;
		sections.clear();
		Arrays.fill(owners, null);
		Arrays.fill(stamps, 0);
		stamp = 0;
	}

	private void resetForRebuild() {
		published = false;
		graph = null;
		sections.clear();
		if (++stamp == 0) {
			Arrays.fill(stamps, 0);
			stamp = 1;
		}
	}

	private boolean contains(RenderSection section) {
		int slot = section.index;
		return slot >= 0 && slot < stamps.length && stamps[slot] == stamp
			&& owners[slot] == section && nodes[slot] == section.getSectionNode();
	}

	private void mark(RenderSection section) {
		int slot = section.index;
		if (slot < 0) return;
		if (slot >= stamps.length) {
			int capacity = Math.max(slot + 1, Math.max(1024, stamps.length * 2));
			owners = Arrays.copyOf(owners, capacity);
			nodes = Arrays.copyOf(nodes, capacity);
			stamps = Arrays.copyOf(stamps, capacity);
		}
		owners[slot] = section;
		nodes[slot] = section.getSectionNode();
		stamps[slot] = stamp;
	}

	boolean reuse(Object[] exact, int count, long topology, int epoch, int arena, Matrix4fc view,
				  Matrix4fc projection, double x, double y, double z) {
		return reuse(projection == null ? null : current(), exact, count, topology, epoch, arena, view, projection, x, y, z);
	}

	boolean reuse(FlatSectionGraph front, Object[] exact, int count, long topology, int epoch, int arena,
				  Matrix4fc view, Matrix4fc projection, double x, double y, double z) {
		if (published && front != null && front == graph && generation == front.generation()
				&& this.topology == topology && this.epoch == epoch && this.arena == arena) {
			int i = 0;
			while (i < count && contains((RenderSection) exact[i])) i++;
			if (i == count) return true;
		}
		resetForRebuild();
		if (front != null) {
			graph = front;
			generation = front.generation();
			this.topology = topology;
			this.epoch = epoch;
			this.arena = arena;
			// Never run the iterative camera-cube offset on the render projection (e.g. reversed depth).
			paddedProjection.set(projection).scaleLocal(0.85f, 0.85f, 1.0f);
			if (guard instanceof FrustumFastCube fast) fast.ephemera$recalculate(view, paddedProjection);
			else guard = new Frustum(view, paddedProjection);
			guard.prepare(x, y, z);
			front.appendMeshCandidates(guard, sections);
			for (int i = 0; i < sections.size(); i++) mark(sections.get(i));
		}
		// Custom projections and mod-added visible sections may lie outside the padded frustum.
		for (int i = 0; i < count; i++) {
			RenderSection section = (RenderSection) exact[i];
			if (front == null || !contains(section)) {
				sections.add(section);
				if (front != null) mark(section);
			}
		}
		return false;
	}
}
