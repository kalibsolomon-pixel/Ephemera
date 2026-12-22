package com.ephemera.engine.client;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.memory.MemoryPressurePolicy;
import com.ephemera.engine.StateInterning;
import com.ephemera.platform.RenderPlatform;
import com.ephemera.render.backend.ReusableSubListView;
import com.ephemera.render.culling.DormantBlockEntityFilter;
import com.ephemera.render.culling.EntityOcclusionManager;
import com.ephemera.render.culling.FastShadowCache;
import com.ephemera.render.culling.ParticleCullingManager;
import com.ephemera.render.culling.RenderStatePool;
import com.ephemera.render.culling.ShadowPiecesListPool;
import com.ephemera.render.engine.RenderTypesEntityCache;
import com.ephemera.render.gui.GuiBlitCache;
import com.ephemera.render.gui.GuiItemStateCache;
import com.ephemera.render.gui.GuiTooltipCache;
import com.ephemera.render.gui.HudLayerReplay;
import com.ephemera.render.gui.HudPacer;
import com.ephemera.render.gui.WorldPreparedTextCache;
import com.ephemera.render.instancing.InstancingPolicy;
import com.ephemera.render.instancing.ModelGeometryCache;
import com.ephemera.render.instancing.ModelInstancing;
import com.ephemera.render.instancing.ParticleGpuFrame;
import com.ephemera.render.terrain.UberGpuBufferHysteresis;
import com.ephemera.visuals.DynamicLightTracker;
import com.ephemera.visuals.HeldWorldLightTracker;

/**
 * Central lifecycle guard that actively prevents world-unload, server-switch, and resource-reload
 * memory leaks across Ephemera's caches and vanilla client hooks.
 *
 * <p>Without explicit teardown on {@code Minecraft.clearClientLevel} and {@code ModelManager.apply},
 * static caches (occlusion level/frustum refs, GUI item state tables holding {@code LocalPlayer} and
 * {@code ClientLevel}, dynamic light level refs, transient model/state interning tables, oversized
 * Vulkan staging rings, and cached GPU samplers) can pin hundreds of megabytes of dead world data.
 *
 * <p>References to the previous level and model interning tables are released even when
 * {@code memoryLeakGuard} is off; that option only controls the full cache sweep.
 */
public final class MemoryLeakGuard {
	private MemoryLeakGuard() {}

	/** Called when leaving a world, switching dimensions/servers, or resetting level render data. */
	public static void onWorldUnload() {
		releaseLevelReferences();
		if (!EphemeraCommon.config().memoryLeakGuard) {
			return;
		}
		EntityOcclusionManager.reset(null);
		ParticleCullingManager.reset();
		FastShadowCache.invalidate();
		DormantBlockEntityFilter.invalidate();
		WorldPreparedTextCache.invalidate();
		RenderTypesEntityCache.clear();
		UberGpuBufferHysteresis.clear();
		HeldWorldLightTracker.clear();
		RenderPlatform.onWorldUnload();
		StateInterning.trim();
		MemoryPressurePolicy.recordWorldUnloadSweep();
	}

	/** Called right after resource-pack model baking completes. */
	public static void onResourceReloadComplete() {
		// Model dedup tables and cross-tick item model render states must be cleared on every
		// resource reload regardless of whether the full memory-leak sweep is enabled.
		ModelInterning.onReloadComplete();
		InstancingPolicy.onResourceReload();
		GuiItemStateCache.clear();
		GuiBlitCache.clearAll();
		GuiTooltipCache.clear();
		HudLayerReplay.clearAll();
		if (!EphemeraCommon.config().memoryLeakGuard) {
			return;
		}
		StateInterning.trim();
		FastShadowCache.invalidate();
		DormantBlockEntityFilter.invalidate();
		WorldPreparedTextCache.invalidate();
		RenderTypesEntityCache.clear();
		RenderPlatform.onResourceReloadComplete();
		MemoryPressurePolicy.recordResourceReloadSweep();
	}

	/** Drops static references that would otherwise keep the previous {@code ClientLevel} and player reachable. */
	private static void releaseLevelReferences() {
		ModelInstancing.clearDispatch();
		ModelGeometryCache.requestClear();
		ParticleGpuFrame.clear();
		RenderStatePool.clear();
		GuiItemStateCache.clear();
		GuiBlitCache.clearAll();
		GuiTooltipCache.clear();
		HudLayerReplay.clearAll();
		HudPacer.forget();
		ReusableSubListView.clearRing();
		DynamicLightTracker.clear();
		HeldWorldLightTracker.clear();
		FastShadowCache.releaseLevel();
		ParticleCullingManager.releaseLevel();
		ShadowPiecesListPool.clear();
	}
}
