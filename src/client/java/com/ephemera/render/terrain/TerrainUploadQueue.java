package com.ephemera.render.terrain;

import com.ephemera.core.terrain.UploadPriority;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.Vec3;

import java.util.Set;

/** Runs on the render thread under the dispatcher's copy lock, only on overflow. */
public final class TerrainUploadQueue {
	private static final UploadPriority BUILD_EDITS = new UploadPriority();
	private static double fx, fy, fz, vx, vy, vz;

	public static synchronized void updateCamera(net.minecraft.client.Camera camera) {
		var facing = camera.forwardVector();
		var mc = Minecraft.getInstance();
		var velocity = mc.player == null || mc.getCameraEntity() != mc.player ? Vec3.ZERO : mc.player.getDeltaMovement();
		fx = facing.x(); fy = facing.y(); fz = facing.z();
		vx = velocity.x; vy = velocity.y; vz = velocity.z;
	}

	/** Snapshot on the worker while the dispatcher owns its task queue. Never read mutable game objects here. */
	public static synchronized void beginBuild(UploadPriority priority, Vec3 eye) {
		priority.copyEditsFrom(BUILD_EDITS);
		priority.begin(1, System.nanoTime(), eye.x, eye.y, eye.z, fx, fy, fz, vx, vy, vz);
	}

	private static final UploadPriority PRIORITY = new UploadPriority();
	private final Object2LongOpenHashMap<Object> waiting = new Object2LongOpenHashMap<>();
	private final Object2IntOpenHashMap<Object> layers = new Object2IntOpenHashMap<>();
	private final ObjectOpenHashSet<Object> partial = new ObjectOpenHashSet<>();
	private final ObjectOpenHashSet<Object> admitted = new ObjectOpenHashSet<>();

	public static synchronized void edited(long section, long nowNs) {
		PRIORITY.edited(section, nowNs);
		BUILD_EDITS.edited(section, nowNs);
	}

	public static synchronized void clearEdits() {
		PRIORITY.clearEdits();
		BUILD_EDITS.clearEdits();
	}

	/** The vertex and index buffers of a layer contribute the same bit. */
	public void collect(int bit, Set<Object> staged, Set<Object> skipped) {
		for (Object key : staged) {
			if (!skipped.contains(key)) layers.put(key, layers.getInt(key) | bit);
		}
	}

	/** One layer of {@code key} waiting outside the uber buffers, ranked with its staged layers. */
	public void add(Object key, int bit) {
		layers.put(key, layers.getInt(key) | bit);
	}

	public int pick(int limit) {
		Minecraft mc = Minecraft.getInstance();
		var camera = mc.gameRenderer.mainCamera();
		var pos = camera.position();
		var facing = camera.forwardVector();
		var velocity = mc.player == null || mc.getCameraEntity() != mc.player ? Vec3.ZERO : mc.player.getDeltaMovement();
		long now = System.nanoTime();
		return pick(limit, now, pos.x, pos.y, pos.z, facing.x(), facing.y(), facing.z(),
			velocity.x, velocity.y, velocity.z);
	}

	int pick(int limit, long now, double cx, double cy, double cz, double fx, double fy, double fz,
			 double vx, double vy, double vz) {
		waiting.keySet().retainAll(layers.keySet());
		partial.retainAll(layers.keySet());
		PRIORITY.begin(limit, now, cx, cy, cz, fx, fy, fz, vx, vy, vz);
		try {
			for (Object key : layers.keySet()) {
				waiting.putIfAbsent(key, now);
				long since = waiting.getLong(key);
				double score;
				if (partial.contains(key)) {
					// Finish interrupted uploads before switching targets as the camera moves.
					score = Double.NEGATIVE_INFINITY;
				} else if (key instanceof SectionMeshRenderCache mesh && mesh.ephemera$hasSectionCoords()) {
					int x = mesh.ephemera$sectionX(), y = mesh.ephemera$sectionY(), z = mesh.ephemera$sectionZ();
					score = PRIORITY.score(SectionPos.asLong(x >> 4, y >> 4, z >> 4), x + 8, y + 8, z + 8, since);
				} else {
					score = PRIORITY.unknownScore(since);
				}
				PRIORITY.offer(key, score);
			}
			int mask = 0;
			for (int i = 0; i < PRIORITY.size() && limit > 0; i++) {
				Object key = PRIORITY.rankedKey(i);
				int bits = layers.getInt(key);
				int cost = Integer.bitCount(bits);
				// A single multi-layer mesh must make progress even at the minimum allowance.
				if (cost > limit && i != 0) continue;
				admitted.add(key);
				mask |= bits;
				limit -= cost;
			}
			return mask;
		} finally {
			PRIORITY.finish();
		}
	}

	public boolean admitted(Object key) {
		return admitted.contains(key);
	}

	/** A deadline or new heap can interrupt the batch between layers. */
	public void finish(int completedLayers) {
		for (Object key : admitted) {
			int mask = layers.getInt(key);
			if ((mask & ~completedLayers) == 0) {
				waiting.removeLong(key);
				partial.remove(key);
			} else if ((mask & completedLayers) != 0) {
				partial.add(key);
			}
		}
		admitted.clear();
		layers.clear();
	}

	/** After finish(), only unselected or partially uploaded meshes remain here. */
	public boolean hasBacklog() {
		return !waiting.isEmpty();
	}

	public void clear() {
		waiting.clear();
		partial.clear();
		admitted.clear();
		layers.clear();
	}
}
