package com.ephemera.render.culling;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.render.SheetCaps;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.core.BlockPos;

/**
 * Hides particles behind walls or past the draw distance, limits how many are drawn, and remembers
 * light values. The game itself drops what is off screen. Render thread only.
 */
public final class ParticleCullingManager {
	private static final int LIGHTS = 4096;
	private static final long LIGHT_LIFETIME_NS = 50_000_000L;
	private static final long[] lightKeys = new long[LIGHTS];
	private static final long[] lightEpochs = new long[LIGHTS];
	private static final int[] lightValues = new int[LIGHTS];
	private static final SheetCaps caps = new SheetCaps();
	private static long lightEpoch = 1;
	private static long lightEpochNs;
	private static boolean active, culling, occlusion, remembersLight;

	private ParticleCullingManager() {}

	public static void beginFrame(Camera camera, long tick) {
		EphemeraConfig cfg = EphemeraCommon.config();
		DrawDistanceLimits.holdParticleCamera(tick);
		culling = cfg.particleCulling;
		occlusion = culling && cfg.particleOcclusionCulling && EntityOcclusionManager.isReadyForParticles(camera);
		remembersLight = cfg.particleLightmapCache;
		caps.beginFrame(cfg.maxParticlesPerSheet);
		long now = System.nanoTime();
		if (now - lightEpochNs >= LIGHT_LIFETIME_NS) invalidateLight();
		active = true;
	}

	public static void endFrame() {
		if (!active) return;
		active = false;
		caps.clear();
	}

	public static void invalidateLight() {
		lightEpoch++;
		lightEpochNs = System.nanoTime();
	}

	/** After the game found the particle on screen. */
	public static boolean hides(SingleQuadParticle particle, SingleQuadParticle.Layer layer, double x, double y, double z, float partialTick) {
		if (!active) return false;
		if (caps.full(layer)) return true;
		if (culling) {
			if (DrawDistanceLimits.hidesParticle(x, y, z)) return true;
			// The center can be a tick ahead of what is drawn; large ones get their full size.
			if (occlusion && EntityOcclusionManager.particleOccludedFast(particle, x, y, z,
					particle.getQuadSize(partialTick) * 1.5 + .25, Double.NaN)) return true;
		}
		return !caps.admit(layer);
	}

	/** -1 when the light at this block is not known. */
	public static int light(BlockPos pos) {
		if (!active || !remembersLight) return -1;
		long key = pos.asLong();
		int slot = slot(key);
		return lightEpochs[slot] == lightEpoch && lightKeys[slot] == key ? lightValues[slot] : -1;
	}

	public static void light(BlockPos pos, int value) {
		if (!active || !remembersLight) return;
		long key = pos.asLong();
		int slot = slot(key);
		lightKeys[slot] = key;
		lightValues[slot] = value;
		lightEpochs[slot] = lightEpoch;
	}

	private static int slot(long key) {
		long mixed = key * 0x9E3779B97F4A7C15L;
		return (int) (mixed >>> 52);
	}
}
