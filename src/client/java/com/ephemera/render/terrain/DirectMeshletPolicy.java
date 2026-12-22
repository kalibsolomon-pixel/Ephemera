package com.ephemera.render.terrain;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.terrain.vulkan.VulkanMeshTerrainEngine;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;

/**
 * Decides whether newly compiled SOLID and CUTOUT layers skip vanilla's vertex upload and live
 * only as meshlets in the Vulkan mesh arena.
 *
 * <p>Only the task-shader path qualifies: it is the one that never hands a meshlet section back
 * to indexed draws. Each change of the decision, a replaced arena or a failed engine starts a
 * new epoch. Sections already built as meshlets cannot be drawn any other way, so leaving an
 * epoch in which any were built rebuilds every section once, on the next frame.
 */
public final class DirectMeshletPolicy {
	private static volatile boolean active;
	private static volatile int epoch = 1;
	private static volatile boolean issued;
	private static int arenaEpoch = Integer.MIN_VALUE;

	private DirectMeshletPolicy() {}

	/** Worker-safe. */
	public static boolean active() {
		return active;
	}

	/** Worker-safe. */
	public static int epoch() {
		return epoch;
	}

	/** A layer was kept only as meshlets in the current epoch. Worker-safe. */
	static void issued() {
		issued = true;
	}

	/** Re-evaluates the policy once per frame, on the render thread, before tickets drain. */
	public static void update() {
		VulkanMeshTerrainEngine engine = VulkanMeshTerrainEngine.get();
		boolean wireframe = SharedConstants.DEBUG_HOTKEYS && Minecraft.getInstance().wireframe;
		boolean now = EphemeraCommon.config().terrainDirectMeshlets && TerrainFeatures.multiDraw() && !wireframe
			&& engine.isAvailable() && engine.usesTaskShader();
		int currentArena = engine.arenaEpoch();
		boolean arenaReplaced = arenaEpoch != Integer.MIN_VALUE && currentArena != arenaEpoch;
		arenaEpoch = currentArena;
		int change = decide(active, now, arenaReplaced, issued);
		if ((change & NEW_EPOCH) == 0) {
			return;
		}
		epoch++;
		issued = false;
		active = now;
		if (now) {
			EphemeraCommon.LOGGER.info("Opaque terrain now uploads as meshlets only (epoch {})", epoch);
		}
		if ((change & REBUILD) != 0) {
			EphemeraCommon.LOGGER.info("Rebuilding terrain: meshlet-only sections can no longer be drawn ({})",
				!now ? "mesh path unavailable" : "mesh arena replaced");
			Minecraft mc = Minecraft.getInstance();
			mc.schedule(() -> mc.levelExtractor.allChanged());
		}
	}

	static final int NEW_EPOCH = 1;
	static final int REBUILD = 2;

	/**
	 * What a frame's re-evaluation changes: a new epoch when the decision flips or the arena was
	 * replaced under an active policy, plus a rebuild when meshlet-only sections were built in the
	 * epoch being left.
	 */
	static int decide(boolean wasActive, boolean nowActive, boolean arenaReplaced, boolean issued) {
		if (wasActive == nowActive && !(wasActive && arenaReplaced)) {
			return 0;
		}
		return NEW_EPOCH | (wasActive && issued ? REBUILD : 0);
	}

	/** Every section is being rebuilt anyway (dispatcher disposed); nothing is lost. */
	public static void sectionsReset() {
		epoch++;
		issued = false;
		arenaEpoch = Integer.MIN_VALUE;
	}
}
