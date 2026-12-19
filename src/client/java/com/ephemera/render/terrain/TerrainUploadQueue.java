package com.ephemera.render.terrain;

import com.ephemera.core.terrain.UploadPriority;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.Vec3;

import java.util.Set;

/** Runs on the render thread under the dispatcher's copy lock, only on overflow. */
public final class TerrainUploadQueue {
	private static final UploadPriority PRIORITY = new UploadPriority();
	private final Object2LongOpenHashMap<Object> waiting = new Object2LongOpenHashMap<>();

	public static void edited(long section, long nowNs) {
		PRIORITY.edited(section, nowNs);
	}

	public static void clearEdits() {
		PRIORITY.clearEdits();
	}

	public void pick(int limit, Set<Object> staged, Set<Object> skipped, ObjectOpenHashSet<Object> overflow) {
		Minecraft mc = Minecraft.getInstance();
		var camera = mc.gameRenderer.mainCamera();
		var pos = camera.position();
		var facing = camera.forwardVector();
		var velocity = mc.player == null || mc.getCameraEntity() != mc.player ? Vec3.ZERO : mc.player.getDeltaMovement();
		long now = System.nanoTime();
		PRIORITY.begin(limit, now, pos.x, pos.y, pos.z, facing.x(), facing.y(), facing.z(),
			velocity.x, velocity.y, velocity.z);
		try {
			for (Object key : staged) {
				if (skipped.contains(key)) continue;
				long since = waiting.getOrDefault(key, now);
				double score;
				if (key instanceof SectionMeshRenderCache mesh && mesh.ephemera$hasSectionCoords()) {
					int x = mesh.ephemera$sectionX(), y = mesh.ephemera$sectionY(), z = mesh.ephemera$sectionZ();
					score = PRIORITY.score(SectionPos.asLong(x >> 4, y >> 4, z >> 4), x + 8, y + 8, z + 8, since);
				} else {
					score = PRIORITY.unknownScore(since);
				}
				Object loser = PRIORITY.offer(key, score);
				if (loser != null) overflow.add(loser);
			}
		} finally {
			PRIORITY.finish();
		}
	}

	/** Only keys still held out of this upload may retain their age. */
	public void retain(Set<Object> deferred) {
		if (deferred.isEmpty()) {
			waiting.clear();
			return;
		}
		waiting.keySet().retainAll(deferred);
		long now = System.nanoTime();
		for (Object key : deferred) waiting.putIfAbsent(key, now);
	}

	public void remove(Object key) {
		waiting.removeLong(key);
	}
}
