package com.ephemera.render.terrain;

import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.core.pacing.FrameBudgetPacer;
import com.ephemera.core.terrain.FastFrustumMath;
import com.ephemera.core.terrain.QuadBuckets;
import com.ephemera.core.terrain.RegionSlots;
import com.ephemera.core.visuals.ChunkFadeMath;
import com.ephemera.mixin.client.terrain.TerrainFogRendererAccessor;
import com.ephemera.mixin.client.terrain.TerrainRenderSectionFadeAccessor;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.render.terrain.vulkan.MeshVisibilityBatch;
import com.ephemera.render.terrain.vulkan.VulkanMeshSectionHandle;
import com.ephemera.render.terrain.vulkan.VulkanMeshTerrainEngine;
import com.ephemera.visuals.VisualsRuntime;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.EnumMap;
import java.util.List;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Util;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;

/**
 * 26.3 allocation-light replacement for {@code LevelRenderer.prepareChunkRendersIndirect}.
 *
 * <p>Combines:
 * <ul>
 *   <li>Direct {@link SectionMeshRenderCache} + precomputed {@link SectionDrawState} reads (zero
 *   per-section {@code HashMap}/{@code EnumMap} lookups or heap offset divisions);</li>
 *   <li>Region-relative vertex baking so settled sections in the same 16x8x16-section region share
 *   a single 16-byte {@code ChunkSectionInfo} entry in {@link InstanceBufferRing};</li>
 *   <li>26.3 native {@code MULTIDRAW_TERRAIN} indirect batching ({@link RegionalChunkBatchPlan}),
 *   plus zero-upload steady-state frame-plan reuse;</li>
 *   <li>Vulkan {@code VK_EXT_mesh_shader} single-pass Task+Mesh rendering for SOLID &amp; CUTOUT;</li>
 *   <li>Fog occlusion, directional face-bucket culling, and visible-only animated sprite stamping.</li>
 * </ul>
 *
 * <p>When disabled or on unsupported hardware, returns {@code null} so vanilla's
 * {@code prepareChunkRendersIndirect} runs (with {@code TerrainLevelRendererChunkBatchMixin}'s
 * baked-origin fix active). Render thread only.
 */
public final class ChunkRenderBatcher {
	private static final ChunkSectionLayer[] LAYERS = ChunkSectionLayer.values();
	private static final int LAYER_COUNT = LAYERS.length;
	private static final int TRANSLUCENT = ChunkSectionLayer.TRANSLUCENT.ordinal();
	/** Anchored L-infinity camera radius within which a regional plan stays conservatively valid. */
	private static final double REUSE_MOVE_RADIUS = 0.25;
	/** Anchored L-infinity camera radius within which per-section directional bucket spans stay valid. */
	private static final double DIR_CULL_REUSE_RADIUS = 0.25;
	private static final double FOG_PADDING = 1.0 + REUSE_MOVE_RADIUS;
	private static final double CULL_MARGIN = 0.5 + REUSE_MOVE_RADIUS + DIR_CULL_REUSE_RADIUS;
	private static final long SPRITE_RESTAMP_MS = 50L;
	private static final boolean FADE_ACCESSOR =
		TerrainRenderSectionFadeAccessor.class.isAssignableFrom(SectionRenderDispatcher.RenderSection.class);
	private static final boolean SWAP_HOOK =
		SectionMeshSwapHook.class.isAssignableFrom(SectionRenderDispatcher.RenderSection.class);
	private static final boolean DIAG = Boolean.getBoolean("ephemera.diag.terrain");
	private static final EnumMap<ChunkSectionLayer, List<ChunkSectionsToRender.GpuMultiDrawIndexedIndirect>> EMPTY_DRAW_GROUPS =
		createEmptyDrawGroups();
	private static final ChunkRenderBatcher INSTANCE = new ChunkRenderBatcher();

	private static EnumMap<ChunkSectionLayer, List<ChunkSectionsToRender.GpuMultiDrawIndexedIndirect>> createEmptyDrawGroups() {
		EnumMap<ChunkSectionLayer, List<ChunkSectionsToRender.GpuMultiDrawIndexedIndirect>> map = new EnumMap<>(ChunkSectionLayer.class);
		for (ChunkSectionLayer layer : LAYERS) {
			map.put(layer, List.of());
		}
		return map;
	}

	private final Matrix4f frameModelView = new Matrix4f();
	private final RegionalChunkBatchPlan plan = new RegionalChunkBatchPlan();
	private final InstanceBufferRing instanceRing = new InstanceBufferRing();
	private final RegionSlots regionInstances = new RegionSlots();
	private SectionMeshRenderCache[] spriteSectionsBuf = new SectionMeshRenderCache[256];
	private int spriteSectionCount;

	// Flat per-instance ChunkSectionInfo arrays packed into InstanceBufferRing (zero GC).
	private int[] instX = new int[256];
	private int[] instY = new int[256];
	private int[] instZ = new int[256];
	private float[] instVis = new float[256];
	private int instCount;

	// Fading sections inside the instance buffer: only their visibility float updates during reuse.
	private SectionRenderDispatcher.RenderSection[] fadingSections = new SectionRenderDispatcher.RenderSection[32];
	private int[] fadingIndices = new int[32];
	private int fadingCount;

	// Vulkan VK_EXT_mesh_shader task lists & fading handles (zero GC across frames).
	private int[] meshSolidTasks = new int[1024];
	private int meshSolidTaskCount;
	private int[] meshCutoutTasks = new int[1024];
	private int meshCutoutTaskCount;
	private int[] meshSolidTaskScratch = new int[0];
	private int[] meshCutoutTaskScratch = new int[0];
	private int meshSectionCount;
	private long meshTaskVersion;
	private int meshActiveLayerMask;
	private final MeshVisibilityBatch visibilityBatch = new MeshVisibilityBatch();
	private SectionRenderDispatcher.RenderSection[] meshFadingSections = new SectionRenderDispatcher.RenderSection[64];
	private VulkanMeshSectionHandle[] meshFadingHandles = new VulkanMeshSectionHandle[64];
	private int meshFadingCount;

	// Decoupled, O(1) two-tier (nearby <= 48 blocks vs distant) pending Vulkan mesh upload queue
	// drained under the shared frame streaming budget without rebuilding the draw plan every frame.
	private final MeshUploadPromotions promotions = new MeshUploadPromotions();
	private SectionMeshRenderCache[] nearPendingCaches = new SectionMeshRenderCache[32];
	private float[] nearPendingVis = new float[32];
	private int nearPendingCount;
	private SectionMeshRenderCache[] farPendingCaches = new SectionMeshRenderCache[64];
	private float[] farPendingVis = new float[64];
	private int farPendingCount;

	private int lastSectionCount;
	private long reusedFrames;
	private long rebuiltFrames;
	private long lastDiagMs;

	// What the current regional plan was built from (frame-plan reuse).
	private boolean planValid;
	private @Nullable SectionRenderDispatcher planDispatcher;
	private int planEpoch;
	private long planTopology;
	private long planIndexReplace;
	private long planDigest1;
	private long planDigest2;
	private int planDigestSize = -1;
	private Object[] planSections = new Object[0];
	private int planSectionCount;
	private boolean planHasCamera;
	private double planCamX;
	private double planCamY;
	private double planCamZ;
	private boolean planFogCull;
	private float planEnvEnd;
	private float planRdEnd;
	private int planCullMask;
	private int planAtlasWidth;
	private int planAtlasHeight;
	private boolean planTrackSprites;
	private boolean planMeshActive;
	private boolean planCamIndependent;
	private boolean planSortTranslucent;
	private long planFadeMs;
	private boolean planSmoothFade;
	private long lastSpriteStamp = Long.MIN_VALUE / 4;
	private int uploadArenaEpoch = Integer.MIN_VALUE;

	// Per-frame camera, fog, and fade state.
	private boolean fogCull;
	private float envEnd;
	private float rdEnd;
	private boolean hasCamera;
	private double camX;
	private double camY;
	private double camZ;
	private int camBlockX;
	private int camBlockY;
	private int camBlockZ;
	private float camOffX;
	private float camOffY;
	private float camOffZ;
	private @Nullable Matrix4fc camProjection;
	private int atlasWidth;
	private int atlasHeight;
	private boolean frameSmoothFade;
	private long frameVanillaFadeMs;
	private long frameEffectiveFadeMs;

	private ChunkRenderBatcher() {
	}

	public static ChunkRenderBatcher get() {
		return INSTANCE;
	}

	/** Instance entries written last frame (shared regions plus fading/unbaked sections). */
	public int lastSectionCount() {
		return lastSectionCount;
	}

	/** Frames that reused an unchanged regional plan instead of rebuilding it (cumulative). */
	public long reusedFrames() {
		return reusedFrames;
	}

	/** Indirect commands and batches of the last regional frame. */
	public RegionalChunkBatchPlan plan() {
		return plan;
	}

	/** The regional plan built for {@code target}, or null when it was built some other way. */
	public static @Nullable RegionalChunkBatchPlan planFor(ChunkSectionsToRender target) {
		RegionalChunkBatchPlan p = INSTANCE.plan;
		return p.isFor(target) ? p : null;
	}

	/** Drops frame state and GPU command/instance buffers; called on dispatcher disposal / world unload. */
	public void release() {
		plan.release();
		instanceRing.close();
		VulkanMeshTerrainEngine.get().resetSections();
		com.ephemera.core.terrain.MeshletBaker.clearPool();
		com.ephemera.render.fastwrite.FrameSubmitMatrixPool.release();
		planValid = false;
		planCamIndependent = false;
		uploadArenaEpoch = Integer.MIN_VALUE;
		planDispatcher = null;
		java.util.Arrays.fill(planSections, null);
		if (planSections.length > 4096) {
			planSections = new Object[0];
		}
		planSectionCount = 0;
		clearFading();
		clearMeshFading();
		clearPendingMeshUploads(true);
		if (fadingSections.length > 4096) {
			fadingSections = new SectionRenderDispatcher.RenderSection[32];
			fadingIndices = new int[32];
		}
		if (instX.length > 16384) {
			instX = new int[256];
			instY = new int[256];
			instZ = new int[256];
			instVis = new float[256];
		}
		instCount = 0;
		meshSolidTaskCount = 0;
		meshCutoutTaskCount = 0;
		meshSectionCount = 0;
		meshActiveLayerMask = 0;
		if (meshSolidTasks.length > 16384) {
			meshSolidTasks = new int[1024];
		}
		if (meshCutoutTasks.length > 16384) {
			meshCutoutTasks = new int[1024];
		}
		if (spriteSectionCount > 0) {
			java.util.Arrays.fill(spriteSectionsBuf, 0, spriteSectionCount, null);
			spriteSectionCount = 0;
		}
		if (spriteSectionsBuf.length > 1024) {
			spriteSectionsBuf = new SectionMeshRenderCache[256];
		}
		regionInstances.reset();
		TerrainTopology.bumpTopology();
	}

	/**
	 * Builds the frame's regional multi-draw chunk plan, or returns null to let vanilla's
	 * {@code prepareChunkRendersIndirect} run.
	 */
	public static @Nullable ChunkSectionsToRender tryPrepare(@Nullable SectionRenderDispatcher dispatcher,
															 ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections,
															 Matrix4fc modelViewMatrix, boolean sortTranslucent,
															 TextureManager textureManager,
															 LevelRenderState levelRenderState,
															 OptionsRenderState optionsRenderState) {
		INSTANCE.plan.bind(null);
		if (dispatcher == null || !TerrainFeatures.multiDraw()) {
			return null;
		}
		int epoch = ((SectionDispatcherEpoch) dispatcher).ephemera$epoch();
		if (epoch <= 0) {
			return null;
		}
		try {
			return INSTANCE.prepare(dispatcher, epoch, visibleSections, modelViewMatrix, sortTranslucent,
				textureManager, levelRenderState, optionsRenderState);
		} catch (Throwable t) {
			TerrainFeatures.disableMultiDraw(t);
			INSTANCE.planValid = false;
			INSTANCE.plan.begin(sortTranslucent);
			return null;
		}
	}

	private ChunkSectionsToRender prepare(SectionRenderDispatcher dispatcher, int epoch,
										  ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections,
										  Matrix4fc modelViewMatrix, boolean sortTranslucent,
										  TextureManager textureManager, LevelRenderState levelRenderState,
										  OptionsRenderState optionsRenderState) {
		long now = Util.getMillis();
		VisibleSpriteTracker.beginFrame(now);

		GpuTextureView blockAtlas = textureManager.getTexture(TextureAtlas.LOCATION_BLOCKS).getTextureView();
		atlasWidth = blockAtlas.getWidth(0);
		atlasHeight = blockAtlas.getHeight(0);
		frameModelView.set(modelViewMatrix);
		setupCamera(levelRenderState.cameraRenderState);
		setupFade(optionsRenderState);

		boolean cull = hasCamera && TerrainFeatures.directionalCulling();
		boolean wireframe = levelRenderState.renderWireframeTerrain;
		int cullMask = 0;
		for (int l = 0; l < LAYER_COUNT; l++) {
			RenderPipeline pipeline = LAYERS[l].pipeline(true);
			boolean layerCull = cull && l != TRANSLUCENT && (wireframe ? RenderPipelines.WIREFRAME_MULTIDRAW : pipeline).isCull();
			if (layerCull) {
				cullMask |= 1 << l;
			}
		}

		boolean trackSprites = VisibleSpriteTracker.trackingFrame();
		boolean meshActive = !wireframe && VulkanMeshTerrainEngine.get().beginFrame();
		int arenaEpoch = meshActive ? VulkanMeshTerrainEngine.get().arenaEpoch() : -1;
		if (arenaEpoch != uploadArenaEpoch) {
			clearPendingMeshUploads(false);
			uploadArenaEpoch = arenaEpoch;
			planValid = false;
		} else if (meshActive && (nearPendingCount | farPendingCount) != 0) {
			VulkanMeshTerrainEngine engine = VulkanMeshTerrainEngine.get();
			drainPendingMeshUploads(engine, arenaEpoch, now);
			meshActive = engine.isFrameReady();
		}
		if (promotions.due(now)) planValid = false;
		if (canReusePlan(dispatcher, epoch, visibleSections, trackSprites, cullMask, meshActive, sortTranslucent)) {
			ChunkSectionsToRender reused = reuseRegional(trackSprites, now, meshActive, cull);
			if (reused != null) {
				return reused;
			}
			meshActive = !wireframe && VulkanMeshTerrainEngine.get().isFrameReady();
		}
		return prepareRegional(dispatcher, epoch, visibleSections, now,
			trackSprites, cullMask, meshActive, cull, sortTranslucent);
	}

	private void setupFade(@Nullable OptionsRenderState options) {
		frameSmoothFade = VisualsRuntime.smoothChunkFade();
		long vanillaMs = options != null ? Util.toMillis(options.chunkSectionFadeInTime) : 0L;
		frameVanillaFadeMs = vanillaMs;
		long effective = vanillaMs;
		if (vanillaMs > 0L && frameSmoothFade) {
			long configured = ChunkFadeMath.fadeDurationMs(VisualsRuntime.cfg().visualChunkFadeDurationSeconds);
			if (configured > 0L) {
				effective = configured;
			}
		}
		frameEffectiveFadeMs = effective;
	}

	private void setupCamera(@Nullable CameraRenderState camera) {
		fogCull = false;
		envEnd = Float.MAX_VALUE;
		rdEnd = Float.MAX_VALUE;
		hasCamera = false;
		camProjection = null;
		Vec3 pos = camera != null ? camera.pos : null;
		if (pos == null) {
			return;
		}
		hasCamera = true;
		camX = pos.x;
		camY = pos.y;
		camZ = pos.z;
		BlockPos bp = camera.blockPos;
		camBlockX = bp != null ? bp.getX() : (int) Math.floor(camX);
		camBlockY = bp != null ? bp.getY() : (int) Math.floor(camY);
		camBlockZ = bp != null ? bp.getZ() : (int) Math.floor(camZ);
		camOffX = (float) (camBlockX - camX);
		camOffY = (float) (camBlockY - camY);
		camOffZ = (float) (camBlockZ - camZ);
		camProjection = camera.projectionMatrix;
		if (TerrainFeatures.fogOcclusion() && TerrainFogRendererAccessor.getEphemeraFogEnabled()) {
			FogData fog = camera.fogData;
			if (fog != null && fog.color.w() >= 1.0f) {
				float effectiveEnv = FastFrustumMath.effectiveFogEnd(fog.environmentalStart, fog.environmentalEnd);
				float effectiveRd = FastFrustumMath.effectiveFogEnd(fog.renderDistanceStart, fog.renderDistanceEnd);
				if (effectiveEnv < Float.MAX_VALUE || effectiveRd < Float.MAX_VALUE) {
					fogCull = true;
					envEnd = effectiveEnv;
					rdEnd = effectiveRd;
				}
			}
		}
	}

	private float visibility(SectionRenderDispatcher.RenderSection section, long now) {
		long effectiveMs = frameEffectiveFadeMs;
		if (effectiveMs <= 0L) {
			return 1.0f;
		}
		if (SWAP_HOOK) {
			return ((SectionMeshSwapHook) section).ephemera$visibility(now, effectiveMs, frameSmoothFade);
		}
		if (FADE_ACCESSOR) {
			long uploaded = ((TerrainRenderSectionFadeAccessor) section).getEphemeraUploadedTime();
			if (now - uploaded >= effectiveMs) {
				return 1.0f;
			}
		}
		return section.getVisibility(now, frameVanillaFadeMs);
	}

	private static volatile boolean planDigestConfirmed;

	private static boolean planDigestActive() {
		if (planDigestConfirmed) {
			return !MixinHealth.hasFailed("SectionOcclusionGraphDigestMixin");
		}
		boolean ready = MixinHealth.isApplied("SectionOcclusionGraphDigestMixin")
			&& MixinHealth.isApplied("TerrainLevelRendererChunkBatchMixin")
			&& !MixinHealth.hasFailed("SectionOcclusionGraphDigestMixin");
		if (ready) {
			planDigestConfirmed = true;
		}
		return ready;
	}

	private boolean canReusePlan(SectionRenderDispatcher dispatcher, int epoch,
								 ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections,
								 boolean trackSprites, int cullMask, boolean meshActive,
								 boolean sortTranslucent) {
		if (!planValid || !TerrainFeatures.planReuse()
			|| dispatcher != planDispatcher || epoch != planEpoch
			|| planTopology != TerrainTopology.topology()
			|| planIndexReplace != TerrainTopology.indexReplace()
			|| hasCamera != planHasCamera
			|| (!planCamIndependent && !(Math.abs(camX - planCamX) <= REUSE_MOVE_RADIUS
				&& Math.abs(camY - planCamY) <= REUSE_MOVE_RADIUS
				&& Math.abs(camZ - planCamZ) <= REUSE_MOVE_RADIUS))
			|| fogCull != planFogCull || Float.compare(envEnd, planEnvEnd) != 0 || Float.compare(rdEnd, planRdEnd) != 0
			|| cullMask != planCullMask || atlasWidth != planAtlasWidth || atlasHeight != planAtlasHeight
			|| trackSprites != planTrackSprites || meshActive != planMeshActive
			|| sortTranslucent != planSortTranslucent
			|| frameEffectiveFadeMs != planFadeMs || frameSmoothFade != planSmoothFade
			|| !plan.reusable()) {
			return false;
		}
		int size = visibleSections.size();
		if (size != planSectionCount) {
			return false;
		}
		// O(1) fast path: the wave-3 rolling digest is order-sensitive over the same packed
		// section nodes the plan captured, so a matching snapshot proves this frame's refilled
		// list is the plan's list. The element walk stays as the digest-inactive fallback.
		if (planDigestSize >= 0) {
			return planDigestSize == size
				&& TerrainTopology.visibleSectionsDigestSize == size
				&& planDigest1 == TerrainTopology.visibleSectionsDigest1
				&& planDigest2 == TerrainTopology.visibleSectionsDigest2;
		}
		Object[] elements = visibleSections.elements();
		Object[] last = planSections;
		for (int i = 0; i < size; i++) {
			if (elements[i] != last[i]) {
				return false;
			}
		}
		return true;
	}

	/** Re-arms last frame's plan with zero indirect upload and (when settled) zero instance upload. */
	private @Nullable ChunkSectionsToRender reuseRegional(boolean trackSprites, long now,
														  boolean meshActive, boolean dirCull) {
		boolean anySettled = false;
		boolean instDirty = false;
		for (int i = 0; i < fadingCount; i++) {
			float v = visibility(fadingSections[i], now);
			int idx = fadingIndices[i];
			if (v != instVis[idx]) {
				instVis[idx] = v;
				instDirty = true;
			}
			if (v == 1.0f) {
				anySettled = true;
			}
		}
		if (anySettled) {
			planValid = false;
		}
		if (meshActive && (meshSolidTaskCount + meshCutoutTaskCount) > 0) {
			visibilityBatch.clear();
			int i = 0;
			while (i < meshFadingCount) {
				float vis = visibility(meshFadingSections[i], now);
				VulkanMeshSectionHandle h = meshFadingHandles[i];
				visibilityBatch.add(h, vis);
				if (vis == 1.0f) {
					int last = --meshFadingCount;
					meshFadingSections[i] = meshFadingSections[last];
					meshFadingHandles[i] = meshFadingHandles[last];
					meshFadingSections[last] = null;
					meshFadingHandles[last] = null;
				} else {
					i++;
				}
			}
			if (!VulkanMeshTerrainEngine.get().prepareFrame(
				meshSolidTasks, meshSolidTaskCount,
				meshCutoutTasks, meshCutoutTaskCount,
				meshTaskVersion, meshActiveLayerMask,
				visibilityBatch,
				frameModelView, camProjection, camBlockX, camBlockY, camBlockZ,
				camOffX, camOffY, camOffZ, atlasWidth, atlasHeight,
				fogCull, envEnd, rdEnd, dirCull)) {
				planValid = false;
				return null;
			}
		}

		GpuBufferSlice terrainTransformUbo = RenderSystem.getDynamicUniforms()
			.writeTerrainTransform(frameModelView, atlasWidth, atlasHeight);
		GpuBufferSlice updatedInst = instDirty && instCount > 0
			? instanceRing.upload(instX, instY, instZ, instVis, instCount)
			: null;
		if (!plan.reuse(terrainTransformUbo, updatedInst)) {
			return null;
		}
		int maxIndices = plan.maxIndicesRequired();
		if (maxIndices > 0) {
			RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS).requestIndexCount(maxIndices);
		}
		if (trackSprites && now - lastSpriteStamp >= SPRITE_RESTAMP_MS) {
			SectionMeshRenderCache[] caches = spriteSectionsBuf;
			for (int i = 0, n = spriteSectionCount; i < n; i++) {
				SectionMeshRenderCache c = caches[i];
				VisibleSpriteTracker.markSection(c, now);
				c.ephemera$setLastSpriteStampMs(now);
			}
			lastSpriteStamp = now;
		}
		reusedFrames++;
		ChunkSectionsToRender result = new ChunkSectionsToRender.DrawIndirect(
			terrainTransformUbo, EMPTY_DRAW_GROUPS, maxIndices, updatedInst);
		plan.bind(result);
		return result;
	}

	// Scratch outputs shared between prepareRegionalVulkanTaskMeshLoop and emitRegionalFallbackLayers.
	private int[] prepSolidTasks;
	private int[] prepCutoutTasks;
	private int prepSolidCount;
	private int prepCutoutCount;
	private int prepMeshSections;
	private int prepActiveMeshMask;
	private int prepFogCulled;
	private int prepUnbakedCount;
	private boolean prepUsedCpuDirCull;
	private long prepLastRegionKey;
	private int prepLastRegionInst;

	private void maybeEnqueuePendingMeshUpload(SectionMeshRenderCache cache, float visibility,
												double cx, double cy, double cz) {
		if (cache.ephemera$isPendingMeshUpload()) {
			return;
		}
		SectionLayout layout = cache.ephemera$layout();
		if (layout != null && layout.hasCpuMeshlets()) {
			double sdx = (layout.sectionX + 8.0) - cx;
			double sdy = (layout.sectionY + 8.0) - cy;
			double sdz = (layout.sectionZ + 8.0) - cz;
			boolean near = (sdx * sdx + sdy * sdy + sdz * sdz) <= 2304.0;
			enqueuePendingMeshUpload(cache, visibility, near);
		}
	}

	private void stampAndRecordSprites(SectionMeshRenderCache cache, long now) {
		if (now - cache.ephemera$lastSpriteStampMs() >= SPRITE_RESTAMP_MS) {
			VisibleSpriteTracker.markSection(cache, now);
			cache.ephemera$setLastSpriteStampMs(now);
		}
		int n = spriteSectionCount;
		SectionMeshRenderCache[] buf = spriteSectionsBuf;
		if (n == buf.length) {
			buf = spriteSectionsBuf = java.util.Arrays.copyOf(buf, n * 2);
		}
		buf[n] = cache;
		spriteSectionCount = n + 1;
	}

	private void emitRegionalFallbackLayers(SectionRenderDispatcher.RenderSection section,
											SectionMeshRenderCache cache, int epoch, int mask,
											float visibility, double cx, double cy, double cz, int cullMask) {
		SectionDrawState state = cache.ephemera$drawState(epoch);
		if (state == null) {
			return;
		}
		SectionLayout layout = cache.ephemera$layout();
		boolean regionShared = layout != null && layout.regionRelative && visibility == 1.0f;
		if (!regionShared && visibility == 1.0f) {
			prepUnbakedCount++;
		}
		int instIdx;
		if (regionShared) {
			long key = layout.regionKey;
			if (key == prepLastRegionKey) {
				instIdx = prepLastRegionInst;
			} else {
				instIdx = findOrAddRegionInstance(key, layout.originX, layout.originY, layout.originZ);
				prepLastRegionKey = key;
				prepLastRegionInst = instIdx;
			}
		} else {
			BlockPos origin = layout == null ? section.getRenderOrigin() : null;
			instIdx = layout != null
				? addInstance(layout.originX, layout.originY, layout.originZ, visibility)
				: addInstance(origin.getX(), origin.getY(), origin.getZ(), visibility);
			if (visibility != 1.0f) {
				trackFading(section, instIdx);
			}
		}
		int custom = state.customIndexMask;
		int directionalLayers = layout != null ? mask & cullMask & ~custom : 0;
		if (directionalLayers != 0 && !(Math.abs(cx - state.lastCamX) <= DIR_CULL_REUSE_RADIUS
			&& Math.abs(cy - state.lastCamY) <= DIR_CULL_REUSE_RADIUS
			&& Math.abs(cz - state.lastCamZ) <= DIR_CULL_REUSE_RADIUS)) {
			state.lastCamX = cx;
			state.lastCamY = cy;
			state.lastCamZ = cz;
			state.validCamLayers = 0;
		}
		do {
			int l = Integer.numberOfTrailingZeros(mask);
			int bit = 1 << l;
			mask &= mask - 1;
			GpuBuffer vertexBuffer = state.vertexBuffers[l];
			int baseVertex = state.baseVertices[l];
			if ((custom & bit) != 0) {
				plan.addIndexed(l, vertexBuffer, state.indexBuffers[l], state.indexTypes[l],
					state.firstIndices[l], state.indexCounts[l], baseVertex, instIdx);
				continue;
			}
			QuadBuckets buckets = (directionalLayers & bit) != 0 ? state.cullBuckets[l] : null;
			if (buckets != null) {
				prepUsedCpuDirCull = true;
				int spanOff = l * SectionDrawState.SPAN_STRIDE;
				int n;
				if ((state.validCamLayers & bit) != 0) {
					n = state.cachedSpanCount[l];
				} else {
					int vm = buckets.visibleMask(cx - layout.sectionX, cy - layout.sectionY, cz - layout.sectionZ, CULL_MARGIN);
					if (vm != state.cachedCullMask[l]) {
						state.cachedCullMask[l] = vm;
						state.cachedSpanCount[l] = buckets.spans(vm, state.cachedSpans, spanOff);
					}
					state.validCamLayers |= bit;
					n = state.cachedSpanCount[l];
				}
				if (n == 1) {
					int start = state.cachedSpans[spanOff];
					plan.addSequential(l, vertexBuffer, baseVertex + (start << 2),
						(state.cachedSpans[spanOff + 1] - start) * 6, instIdx);
				} else if (n > 1) {
					plan.addQuadSpans(l, vertexBuffer, baseVertex, state.cachedSpans, spanOff, n, instIdx);
				}
			} else {
				plan.addSequential(l, vertexBuffer, baseVertex, state.indexCounts[l], instIdx);
			}
		} while (mask != 0);
	}

	/**
	 * Dedicated compact Vulkan Task+Mesh traversal loop for MC 26.3: avoids touching
	 * {@link SectionDrawState}, {@link SectionLayout}, or instance tables for the 95%+ of sections
	 * fully covered by GPU meshlets, keeping register pressure tiny for C2.
	 */
	private void prepareRegionalVulkanTaskMeshLoop(Object[] elements, int size, int epoch, int meshEpoch,
												   long now, boolean trackSprites, int spriteGeneration,
												   int cullMask, int[] solidTasks, int[] cutoutTasks) {
		double cx = camX;
		double cy = camY;
		double cz = camZ;
		double cxMin = cx + FOG_PADDING;
		double cyMin = cy + FOG_PADDING;
		double czMin = cz + FOG_PADDING;
		double cxMax = cx - (16.0 + FOG_PADDING);
		double cyMax = cy - (16.0 + FOG_PADDING);
		double czMax = cz - (16.0 + FOG_PADDING);
		double env = envEnd;
		double rdVal = rdEnd;
		boolean checkEnvFog = fogCull && env < Float.MAX_VALUE;
		boolean checkRdFog = fogCull && rdVal < Float.MAX_VALUE;
		boolean doFog = checkEnvFog || checkRdFog;
		double envSq = checkEnvFog ? (env <= 0.0 ? 0.0 : env * env) : Double.POSITIVE_INFINITY;
		double rdSq = checkRdFog ? (rdVal <= 0.0 ? 0.0 : rdVal * rdVal) : Double.POSITIVE_INFINITY;
		long effectiveFadeMs = frameEffectiveFadeMs;
		boolean fadeEnabled = effectiveFadeMs > 0L;
		boolean smoothFade = frameSmoothFade;
		MeshVisibilityBatch visBatch = visibilityBatch;

		int solidCount = 0;
		int cutoutCount = 0;
		int meshSections = 0;
		int activeMeshMask = 0;
		int fogCulled = 0;
		prepUnbakedCount = 0;
		prepUsedCpuDirCull = false;
		prepLastRegionKey = Long.MIN_VALUE;
		prepLastRegionInst = -1;

		for (int i = 0; i < size; i++) {
			SectionRenderDispatcher.RenderSection section = (SectionRenderDispatcher.RenderSection) elements[i];
			SectionMeshSwapHook hook = (SectionMeshSwapHook) section;
			SectionMeshRenderCache cache = hook.ephemera$compiledCache();
			if (cache == null) {
				continue;
			}
			int mask = cache.ephemera$readyMask(epoch);
			if (mask == 0) {
				continue;
			}
			VulkanMeshSectionHandle h = cache.ephemera$meshHandle();
			boolean meshReady = h != null && !h.released && h.arenaEpoch == meshEpoch;
			if (doFog) {
				int ox, oy, oz;
				if (meshReady) {
					ox = h.sectionX;
					oy = h.sectionY;
					oz = h.sectionZ;
				} else if (cache.ephemera$hasSectionCoords()) {
					ox = cache.ephemera$sectionX();
					oy = cache.ephemera$sectionY();
					oz = cache.ephemera$sectionZ();
				} else {
					BlockPos origin = section.getRenderOrigin();
					ox = origin.getX();
					oy = origin.getY();
					oz = origin.getZ();
				}
				double fMinX = ox - cxMin, fMaxX = ox - cxMax;
				double dx = fMinX > 0.0 ? fMinX : (fMaxX < 0.0 ? -fMaxX : 0.0);
				double fMinZ = oz - czMin, fMaxZ = oz - czMax;
				double dz = fMinZ > 0.0 ? fMinZ : (fMaxZ < 0.0 ? -fMaxZ : 0.0);
				double horizSq = dx * dx + dz * dz;
				if (checkRdFog && horizSq >= rdSq) {
					fogCulled++;
					continue;
				}
				double fMinY = oy - cyMin, fMaxY = oy - cyMax;
				double dy = fMinY > 0.0 ? fMinY : (fMaxY < 0.0 ? -fMaxY : 0.0);
				if ((checkRdFog && dy >= rdVal) || (checkEnvFog && horizSq + dy * dy >= envSq)) {
					fogCulled++;
					continue;
				}
			}

			float visibility = (!fadeEnabled || now - hook.ephemera$uploadedTime() >= effectiveFadeMs)
				? 1.0f
				: hook.ephemera$visibility(now, effectiveFadeMs, smoothFade);

			if (meshReady) {
				int handledLayers = h.layerMask & mask;
				if (handledLayers != 0) {
					meshSections++;
					int prefix = h.slotPrefix;
					if ((handledLayers & 1) != 0) {
						int chunks = h.solidTaskChunks;
						if (chunks == 1) {
							if (solidCount == solidTasks.length) {
								solidTasks = java.util.Arrays.copyOf(solidTasks, solidTasks.length * 2);
							}
							solidTasks[solidCount++] = prefix;
						} else if (chunks > 1) {
							if (solidCount + chunks > solidTasks.length) {
								solidTasks = java.util.Arrays.copyOf(solidTasks, Math.max(solidTasks.length * 2, solidCount + chunks));
							}
							for (int c = 0; c < chunks; c++) {
								solidTasks[solidCount++] = prefix | c;
							}
						}
					}
					if ((handledLayers & 2) != 0) {
						int chunks = h.cutoutTaskChunks;
						if (chunks == 1) {
							if (cutoutCount == cutoutTasks.length) {
								cutoutTasks = java.util.Arrays.copyOf(cutoutTasks, cutoutTasks.length * 2);
							}
							cutoutTasks[cutoutCount++] = prefix;
						} else if (chunks > 1) {
							if (cutoutCount + chunks > cutoutTasks.length) {
								cutoutTasks = java.util.Arrays.copyOf(cutoutTasks, Math.max(cutoutTasks.length * 2, cutoutCount + chunks));
							}
							for (int c = 0; c < chunks; c++) {
								cutoutTasks[cutoutCount++] = prefix | c;
							}
						}
					}
					activeMeshMask |= handledLayers;
					if (h.lastVisibility != visibility || h.visibilityIndex >= 0) {
						visBatch.add(h, visibility);
					}
					if (visibility < 1.0f) {
						trackMeshFading(section, h);
					}
					mask &= ~handledLayers;
				}
			} else {
				maybeEnqueuePendingMeshUpload(cache, visibility, cx, cy, cz);
			}

			if (mask != 0) {
				emitRegionalFallbackLayers(section, cache, epoch, mask, visibility, cx, cy, cz, cullMask);
			}

			if (trackSprites && cache.ephemera$needsSpriteStamp(spriteGeneration)) {
				stampAndRecordSprites(cache, now);
			}
		}

		prepSolidTasks = solidTasks;
		prepCutoutTasks = cutoutTasks;
		prepSolidCount = solidCount;
		prepCutoutCount = cutoutCount;
		prepMeshSections = meshSections;
		prepActiveMeshMask = activeMeshMask;
		prepFogCulled = fogCulled;
	}

	private ChunkSectionsToRender prepareRegional(SectionRenderDispatcher dispatcher, int epoch,
												  ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections,
												  long now, boolean trackSprites, int cullMask,
												  boolean meshActive, boolean dirCull, boolean sortTranslucent) {
		long topology = TerrainTopology.topology();
		long indexReplace = TerrainTopology.indexReplace();
		planValid = false;
		int prevFadingCount = fadingCount;
		fadingCount = 0;
		int prevMeshFadingCount = meshFadingCount;
		meshFadingCount = 0;
		visibilityBatch.clear();
		VulkanMeshTerrainEngine meshEngine = meshActive ? VulkanMeshTerrainEngine.get() : null;
		boolean meshTaskMode = meshEngine != null && meshEngine.usesTaskShader();
		int meshEpoch = meshEngine != null ? meshEngine.arenaEpoch() : -1;

		instCount = 0;
		plan.begin(sortTranslucent);
		regionInstances.clear();
		int prevSpriteSectionCount = spriteSectionCount;
		spriteSectionCount = 0;
		long lastRegionKey = Long.MIN_VALUE;
		int lastRegionInst = -1;

		double cx = camX;
		double cy = camY;
		double cz = camZ;
		double cxMin = cx + FOG_PADDING;
		double cyMin = cy + FOG_PADDING;
		double czMin = cz + FOG_PADDING;
		double cxMax = cx - (16.0 + FOG_PADDING);
		double cyMax = cy - (16.0 + FOG_PADDING);
		double czMax = cz - (16.0 + FOG_PADDING);
		double env = envEnd;
		double rdVal = rdEnd;
		boolean checkEnvFog = fogCull && env < Float.MAX_VALUE;
		boolean checkRdFog = fogCull && rdVal < Float.MAX_VALUE;
		boolean doFog = checkEnvFog || checkRdFog;
		double envSq = checkEnvFog ? (env <= 0.0 ? 0.0 : env * env) : Double.POSITIVE_INFINITY;
		double rdSq = checkRdFog ? (rdVal <= 0.0 ? 0.0 : rdVal * rdVal) : Double.POSITIVE_INFINITY;
		int fogCulled = 0;
		int unbakedCount = 0;
		Object[] elements = visibleSections.elements();
		int size = visibleSections.size();
		int[] solidTasks = meshSolidTaskScratch;
		int[] cutoutTasks = meshCutoutTaskScratch;
		if (meshEngine != null) {
			int minCap = Math.max(1024, size + 64);
			if (solidTasks.length < minCap) {
				solidTasks = new int[Integer.highestOneBit(minCap - 1) << 1];
			}
			if (meshTaskMode && cutoutTasks.length < minCap) {
				cutoutTasks = new int[Integer.highestOneBit(minCap - 1) << 1];
			}
		}
		int solidCount = 0;
		int cutoutCount = 0;
		int meshSections = 0;
		int activeMeshMask = 0;
		int computeGroupLimit = meshEngine != null ? meshEngine.computeGroupLimit() : 0;
		int computeMeshletLimit = meshEngine != null ? meshEngine.computeMeshletLimit() : 0;
		int computeSolidMeshlets = 0;
		int computeCutoutMeshlets = 0;
		int spriteGeneration = trackSprites ? VisibleSpriteTracker.generation().id : 0;
		boolean useSwapHook = SWAP_HOOK;
		long effectiveFadeMs = frameEffectiveFadeMs;
		boolean fadeEnabled = effectiveFadeMs > 0L;
		boolean smoothFade = frameSmoothFade;
		boolean usedCpuDirCull = false;

		// Discover missing meshes in the draw traversal. The indexed plan covers them
		// immediately, and the next frame drains uploads outside the dispatcher lock.
		dispatcher.lock();
		try {
			if (meshEngine != null && meshTaskMode && useSwapHook) {
				prepareRegionalVulkanTaskMeshLoop(elements, size, epoch, meshEpoch, now,
					trackSprites, spriteGeneration, cullMask, solidTasks, cutoutTasks);
				solidTasks = prepSolidTasks;
				cutoutTasks = prepCutoutTasks;
				solidCount = prepSolidCount;
				cutoutCount = prepCutoutCount;
				meshSections = prepMeshSections;
				activeMeshMask = prepActiveMeshMask;
				fogCulled = prepFogCulled;
				unbakedCount = prepUnbakedCount;
				usedCpuDirCull = prepUsedCpuDirCull;
			} else {
				for (int i = 0; i < size; i++) {
					SectionRenderDispatcher.RenderSection section = (SectionRenderDispatcher.RenderSection) elements[i];
					SectionMeshRenderCache cache = useSwapHook
						? ((SectionMeshSwapHook) section).ephemera$compiledCache()
						: (section.getSectionMesh() instanceof SectionMeshRenderCache c ? c : null);
					if (cache == null) {
						continue;
					}
					int mask = cache.ephemera$readyMask(epoch);
					if (mask == 0) {
						continue;
					}
					BlockPos origin = null;
					VulkanMeshSectionHandle existingMesh = meshEngine != null ? cache.ephemera$meshHandle() : null;
					boolean meshReady = existingMesh != null && !existingMesh.released && existingMesh.arenaEpoch == meshEpoch;
					SectionLayout layout = meshReady ? null : cache.ephemera$layout();
					if (doFog) {
						int ox, oy, oz;
						if (meshReady) {
							ox = existingMesh.sectionX;
							oy = existingMesh.sectionY;
							oz = existingMesh.sectionZ;
						} else if (layout != null) {
							ox = layout.sectionX;
							oy = layout.sectionY;
							oz = layout.sectionZ;
						} else {
							origin = section.getRenderOrigin();
							ox = origin.getX();
							oy = origin.getY();
							oz = origin.getZ();
						}
						double fMinX = ox - cxMin, fMaxX = ox - cxMax;
						double dx = fMinX > 0.0 ? fMinX : (fMaxX < 0.0 ? -fMaxX : 0.0);
						double fMinZ = oz - czMin, fMaxZ = oz - czMax;
						double dz = fMinZ > 0.0 ? fMinZ : (fMaxZ < 0.0 ? -fMaxZ : 0.0);
						double horizSq = dx * dx + dz * dz;
						if (checkRdFog && horizSq >= rdSq) {
							fogCulled++;
							continue;
						}
						double fMinY = oy - cyMin, fMaxY = oy - cyMax;
						double dy = fMinY > 0.0 ? fMinY : (fMaxY < 0.0 ? -fMaxY : 0.0);
						if ((checkRdFog && dy >= rdVal) || (checkEnvFog && horizSq + dy * dy >= envSq)) {
							fogCulled++;
							continue;
						}
					}

					float visibility;
					if (!fadeEnabled) {
						visibility = 1.0f;
					} else if (useSwapHook) {
						SectionMeshSwapHook hook = (SectionMeshSwapHook) section;
						visibility = (now - hook.ephemera$uploadedTime() >= effectiveFadeMs)
							? 1.0f
							: hook.ephemera$visibility(now, effectiveFadeMs, smoothFade);
					} else {
						visibility = visibility(section, now);
					}

					// Vulkan VK_EXT_mesh_shader fast path for SOLID & CUTOUT.
					if (meshEngine != null) {
						VulkanMeshSectionHandle h = meshReady ? existingMesh : null;
						if (layout != null && layout.hasCpuMeshlets() && !cache.ephemera$isPendingMeshUpload()) {
							// Defer newly visible meshlets to the unlocked frame-head upload drain.
							double sdx = (layout.sectionX + 8.0) - cx;
							double sdy = (layout.sectionY + 8.0) - cy;
							double sdz = (layout.sectionZ + 8.0) - cz;
							boolean near = (sdx * sdx + sdy * sdy + sdz * sdz) <= 2304.0;
							enqueuePendingMeshUpload(cache, visibility, near);
						}
						if (h != null) {
							int handledLayers = h.layerMask & mask;
							// The compute dispatch visits both baked layers of every task. Admit a
							// section only if both fit even if the GPU culls none of its meshlets.
							if (!meshTaskMode && (handledLayers != h.layerMask || solidCount >= computeGroupLimit
								|| h.solidMeshletCount > computeMeshletLimit - computeSolidMeshlets
								|| h.cutoutMeshletCount > computeMeshletLimit - computeCutoutMeshlets)) {
								handledLayers = 0;
							}
							if (handledLayers != 0) {
								meshSections++;
								if (!meshTaskMode) {
									computeSolidMeshlets += h.solidMeshletCount;
									computeCutoutMeshlets += h.cutoutMeshletCount;
									// Compute fallback emits at most one task per visible section.
									solidTasks[solidCount++] = h.slot;
								} else {
									int prefix = h.slotPrefix;
									if ((handledLayers & 1) != 0) {
										int chunks = h.solidTaskChunks;
										if (chunks == 1) {
											if (solidCount == solidTasks.length) {
												solidTasks = java.util.Arrays.copyOf(solidTasks, solidTasks.length * 2);
											}
											solidTasks[solidCount++] = prefix;
										} else if (chunks > 1) {
											if (solidCount + chunks > solidTasks.length) {
												solidTasks = java.util.Arrays.copyOf(solidTasks, Math.max(solidTasks.length * 2, solidCount + chunks));
											}
											for (int c = 0; c < chunks; c++) {
												solidTasks[solidCount++] = prefix | c;
											}
										}
									}
									if ((handledLayers & 2) != 0) {
										int chunks = h.cutoutTaskChunks;
										if (chunks == 1) {
											if (cutoutCount == cutoutTasks.length) {
												cutoutTasks = java.util.Arrays.copyOf(cutoutTasks, cutoutTasks.length * 2);
											}
											cutoutTasks[cutoutCount++] = prefix;
										} else if (chunks > 1) {
											if (cutoutCount + chunks > cutoutTasks.length) {
												cutoutTasks = java.util.Arrays.copyOf(cutoutTasks, Math.max(cutoutTasks.length * 2, cutoutCount + chunks));
											}
											for (int c = 0; c < chunks; c++) {
												cutoutTasks[cutoutCount++] = prefix | c;
											}
										}
									}
								}
								activeMeshMask |= handledLayers;
								if (h.lastVisibility != visibility || h.visibilityIndex >= 0) {
									visibilityBatch.add(h, visibility);
								}
								if (visibility < 1.0f) {
									trackMeshFading(section, h);
								}
								mask &= ~handledLayers;
							}
						}
					}

					if (mask != 0) {
						SectionDrawState state = cache.ephemera$drawState(epoch);
						if (state == null) {
							continue;
						}
						if (meshReady) {
							layout = cache.ephemera$layout();
						}
						boolean regionShared = layout != null && layout.regionRelative && visibility == 1.0f;
						if (!regionShared && visibility == 1.0f) {
							unbakedCount++;
						}

						int instIdx;
						if (regionShared) {
							long key = layout.regionKey;
							if (key == lastRegionKey) {
								instIdx = lastRegionInst;
							} else {
								instIdx = findOrAddRegionInstance(key, layout.originX, layout.originY, layout.originZ);
								lastRegionKey = key;
								lastRegionInst = instIdx;
							}
						} else {
							if (origin == null && layout == null) {
								origin = section.getRenderOrigin();
							}
							instIdx = layout != null
								? addInstance(layout.originX, layout.originY, layout.originZ, visibility)
								: addInstance(origin.getX(), origin.getY(), origin.getZ(), visibility);
							if (visibility != 1.0f) {
								trackFading(section, instIdx);
							}
						}

						int custom = state.customIndexMask;
						int directionalLayers = layout != null ? mask & cullMask & ~custom : 0;
						if (directionalLayers != 0 && !(Math.abs(cx - state.lastCamX) <= DIR_CULL_REUSE_RADIUS
							&& Math.abs(cy - state.lastCamY) <= DIR_CULL_REUSE_RADIUS
							&& Math.abs(cz - state.lastCamZ) <= DIR_CULL_REUSE_RADIUS)) {
							state.lastCamX = cx;
							state.lastCamY = cy;
							state.lastCamZ = cz;
							state.validCamLayers = 0;
						}

						do {
							int l = Integer.numberOfTrailingZeros(mask);
							int bit = 1 << l;
							mask &= mask - 1;
							GpuBuffer vertexBuffer = state.vertexBuffers[l];
							int baseVertex = state.baseVertices[l];
							if ((custom & bit) != 0) {
								plan.addIndexed(l, vertexBuffer, state.indexBuffers[l], state.indexTypes[l],
									state.firstIndices[l], state.indexCounts[l], baseVertex, instIdx);
								continue;
							}
							QuadBuckets buckets = (directionalLayers & bit) != 0 ? state.cullBuckets[l] : null;
							if (buckets != null) {
								usedCpuDirCull = true;
								int spanOff = l * SectionDrawState.SPAN_STRIDE;
								int n;
								if ((state.validCamLayers & bit) != 0) {
									n = state.cachedSpanCount[l];
								} else {
									int vm = buckets.visibleMask(cx - layout.sectionX, cy - layout.sectionY, cz - layout.sectionZ, CULL_MARGIN);
									if (vm != state.cachedCullMask[l]) {
										state.cachedCullMask[l] = vm;
										state.cachedSpanCount[l] = buckets.spans(vm, state.cachedSpans, spanOff);
									}
									state.validCamLayers |= bit;
									n = state.cachedSpanCount[l];
								}
								if (n == 1) {
									int start = state.cachedSpans[spanOff];
									plan.addSequential(l, vertexBuffer, baseVertex + (start << 2),
										(state.cachedSpans[spanOff + 1] - start) * 6, instIdx);
								} else if (n > 1) {
									plan.addQuadSpans(l, vertexBuffer, baseVertex, state.cachedSpans, spanOff, n, instIdx);
								}
							} else {
								plan.addSequential(l, vertexBuffer, baseVertex, state.indexCounts[l], instIdx);
							}
						} while (mask != 0);
					}

					if (trackSprites && cache.ephemera$needsSpriteStamp(spriteGeneration)) {
						stampAndRecordSprites(cache, now);
					}
				}
			}
		} finally {
			dispatcher.unlock();
		}
		if (spriteSectionCount < prevSpriteSectionCount) {
			java.util.Arrays.fill(spriteSectionsBuf, spriteSectionCount, prevSpriteSectionCount, null);
		}
		if (fadingCount < prevFadingCount) {
			java.util.Arrays.fill(fadingSections, fadingCount, prevFadingCount, null);
		}
		if (meshFadingCount < prevMeshFadingCount) {
			java.util.Arrays.fill(meshFadingSections, meshFadingCount, prevMeshFadingCount, null);
			java.util.Arrays.fill(meshFadingHandles, meshFadingCount, prevMeshFadingCount, null);
		}

		updateMeshTaskLists(solidTasks, solidCount, cutoutTasks, cutoutCount);
		meshSectionCount = meshSections;
		meshActiveLayerMask = activeMeshMask;
		if (trackSprites) {
			lastSpriteStamp = now;
		}
		if (meshEngine != null && (meshSolidTaskCount + meshCutoutTaskCount) > 0) {
			if (!meshEngine.prepareFrame(
				meshSolidTasks, meshSolidTaskCount,
				meshCutoutTasks, meshCutoutTaskCount,
				meshTaskVersion, meshActiveLayerMask,
				visibilityBatch,
				frameModelView, camProjection, camBlockX, camBlockY, camBlockZ,
				camOffX, camOffY, camOffZ, atlasWidth, atlasHeight,
				fogCull, envEnd, rdEnd, dirCull)) {
				// Same-frame indexed fallback so no opaque terrain disappears on mesh failure.
				return prepareRegional(dispatcher, epoch, visibleSections, now,
					trackSprites, cullMask, false, dirCull, sortTranslucent);
			}
		}

		lastSectionCount = instCount;
		rebuiltFrames++;

		GpuBufferSlice terrainTransformUbo = RenderSystem.getDynamicUniforms()
			.writeTerrainTransform(frameModelView, atlasWidth, atlasHeight);
		GpuBufferSlice instSlice = instCount > 0
			? instanceRing.upload(instX, instY, instZ, instVis, instCount)
			: null;
		plan.finish(terrainTransformUbo, instSlice);
		int maxIndices = plan.maxIndicesRequired();
		if (maxIndices > 0) {
			RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS).requestIndexCount(maxIndices);
		}

		if (DIAG && now - lastDiagMs >= 2000L) {
			lastDiagMs = now;
			TerrainFeatures.LOGGER.info("TerrainDiag(26.3): visible={} fogCulled={} meshSec={} meshTasks={}/{} instances={} batches={} cmds={} fading={} unbaked={} sortTrans={} reused={} rebuilt={}",
				size, fogCulled, meshSectionCount, meshSolidTaskCount, meshCutoutTaskCount, instCount, plan.lastBatchCount(), plan.lastCommandCount(), fadingCount, unbakedCount, sortTranslucent, reusedFrames, rebuiltFrames);
		}

		ChunkSectionsToRender result = new ChunkSectionsToRender.DrawIndirect(
			terrainTransformUbo, EMPTY_DRAW_GROUPS, maxIndices, instSlice);
		plan.bind(result);

		boolean digestActive = planDigestActive();
		if (!digestActive) {
			if (planSections.length < size) {
				planSections = new Object[Math.max(size, planSections.length + (planSections.length >> 1))];
			}
			System.arraycopy(elements, 0, planSections, 0, size);
			int clearEnd = Math.min(planSectionCount, planSections.length);
			if (clearEnd > size) {
				java.util.Arrays.fill(planSections, size, clearEnd, null);
			}
		} else if (planSectionCount > 0 && planSections.length > 0) {
			java.util.Arrays.fill(planSections, 0, Math.min(planSectionCount, planSections.length), null);
		}
		planSectionCount = size;
		planDispatcher = dispatcher;
		planEpoch = epoch;
		planTopology = topology;
		planIndexReplace = indexReplace;
		planDigest1 = TerrainTopology.visibleSectionsDigest1;
		planDigest2 = TerrainTopology.visibleSectionsDigest2;
		planDigestSize = digestActive ? size : -1;
		planHasCamera = hasCamera;
		planCamX = camX;
		planCamY = camY;
		planCamZ = camZ;
		planFogCull = fogCull;
		planEnvEnd = envEnd;
		planRdEnd = rdEnd;
		planCullMask = cullMask;
		planAtlasWidth = atlasWidth;
		planAtlasHeight = atlasHeight;
		planTrackSprites = trackSprites;
		planMeshActive = meshActive;
		planCamIndependent = !usedCpuDirCull && (!fogCull || fogCulled == 0);
		planSortTranslucent = sortTranslucent;
		planFadeMs = frameEffectiveFadeMs;
		planSmoothFade = frameSmoothFade;
		// Deferred mesh sections already have valid indexed draws in this plan; pending uploads
		// drain separately at frame head without forcing a full draw-plan rebuild every frame.
		promotions.reset();
		planValid = true;
		return result;
	}

	/** Publish a new ReBAR task-list version only when the ordered GPU input changes. */
	private void updateMeshTaskLists(int[] solid, int solidCount, int[] cutout, int cutoutCount) {
		if (meshSolidTaskCount != solidCount || meshCutoutTaskCount != cutoutCount
			|| !java.util.Arrays.equals(meshSolidTasks, 0, solidCount, solid, 0, solidCount)
			|| !java.util.Arrays.equals(meshCutoutTasks, 0, cutoutCount, cutout, 0, cutoutCount)) {
			meshSolidTaskScratch = meshSolidTasks;
			meshCutoutTaskScratch = meshCutoutTasks;
			meshSolidTasks = solid;
			meshCutoutTasks = cutout;
			meshSolidTaskCount = solidCount;
			meshCutoutTaskCount = cutoutCount;
			meshTaskVersion++;
		} else {
			meshSolidTaskScratch = solid;
			meshCutoutTaskScratch = cutout;
		}
	}

	private void clearPendingMeshUploads(boolean trim) {
		for (int i = 0; i < nearPendingCount; i++) {
			SectionMeshRenderCache c = nearPendingCaches[i];
			if (c != null) {
				c.ephemera$setPendingMeshUpload(false);
				nearPendingCaches[i] = null;
			}
		}
		nearPendingCount = 0;
		for (int i = 0; i < farPendingCount; i++) {
			SectionMeshRenderCache c = farPendingCaches[i];
			if (c != null) {
				c.ephemera$setPendingMeshUpload(false);
				farPendingCaches[i] = null;
			}
		}
		farPendingCount = 0;
		promotions.reset();
		if (trim) {
			if (nearPendingCaches.length > 2048) {
				nearPendingCaches = new SectionMeshRenderCache[32];
				nearPendingVis = new float[32];
			}
			if (farPendingCaches.length > 4096) {
				farPendingCaches = new SectionMeshRenderCache[64];
				farPendingVis = new float[64];
			}
		}
	}

	private void enqueuePendingMeshUpload(SectionMeshRenderCache cache, float vis, boolean near) {
		if (cache.ephemera$isClosed() || cache.ephemera$isPendingMeshUpload()) {
			return;
		}
		cache.ephemera$setPendingMeshUpload(true);
		if (near) {
			int n = nearPendingCount;
			if (n == nearPendingCaches.length) {
				int next = n * 2;
				nearPendingCaches = java.util.Arrays.copyOf(nearPendingCaches, next);
				nearPendingVis = java.util.Arrays.copyOf(nearPendingVis, next);
			}
			nearPendingCaches[n] = cache;
			nearPendingVis[n] = vis;
			nearPendingCount = n + 1;
		} else {
			int n = farPendingCount;
			if (n == farPendingCaches.length) {
				int next = n * 2;
				farPendingCaches = java.util.Arrays.copyOf(farPendingCaches, next);
				farPendingVis = java.util.Arrays.copyOf(farPendingVis, next);
			}
			farPendingCaches[n] = cache;
			farPendingVis[n] = vis;
			farPendingCount = n + 1;
		}
	}

	private void drainPendingMeshUploads(VulkanMeshTerrainEngine meshEngine, int meshEpoch, long now) {
		if (!meshEngine.isFrameReady()) {
			return;
		}
		boolean budgetActive = EphemeraPacerRuntime.beginFrameStreamingBudget();
		FrameBudgetPacer budgetPacer = EphemeraPacerRuntime.budget();
		int uploaded = 0;
		boolean promotedNear = false;
		while ((nearPendingCount | farPendingCount) != 0 && !meshEngine.isFailed()) {
			boolean near = nearPendingCount > 0;
			int priorityFloor = near ? 2 : 1;
			if (budgetActive && !budgetPacer.allowStreamingWork(priorityFloor)) {
				break;
			}
			SectionMeshRenderCache cache;
			float vis;
			if (near) {
				int idx = --nearPendingCount;
				cache = nearPendingCaches[idx];
				vis = nearPendingVis[idx];
				nearPendingCaches[idx] = null;
			} else {
				int idx = --farPendingCount;
				cache = farPendingCaches[idx];
				vis = farPendingVis[idx];
				farPendingCaches[idx] = null;
			}
			if (cache == null) {
				continue;
			}
			cache.ephemera$setPendingMeshUpload(false);
			if (cache.ephemera$isClosed()) {
				continue;
			}
			VulkanMeshSectionHandle existing = cache.ephemera$meshHandle();
			if (existing != null && !existing.released && existing.arenaEpoch == meshEpoch) {
				continue;
			}
			SectionLayout layout = cache.ephemera$layout();
			if (layout == null || !layout.hasCpuMeshlets()) {
				continue;
			}
			long tUp = budgetActive ? System.nanoTime() : 0L;
			VulkanMeshSectionHandle h = meshEngine.uploadSection(layout, vis);
			if (budgetActive) {
				budgetPacer.recordStreamingWork(tUp, System.nanoTime());
			}
			if (h != null) {
				cache.ephemera$setMeshHandle(h);
				uploaded++;
				if (near) {
					promotedNear = true;
				}
			}
		}
		promotions.record(uploaded, promotedNear, now);
	}

	private int findOrAddRegionInstance(long key, int originX, int originY, int originZ) {
		int instance = regionInstances.get(key);
		if (instance < 0) {
			instance = addInstance(originX, originY, originZ, 1.0f);
			regionInstances.put(key, instance);
		}
		return instance;
	}

	private int addInstance(int x, int y, int z, float vis) {
		int idx = instCount;
		if (idx == instX.length) {
			int next = idx * 2;
			instX = java.util.Arrays.copyOf(instX, next);
			instY = java.util.Arrays.copyOf(instY, next);
			instZ = java.util.Arrays.copyOf(instZ, next);
			instVis = java.util.Arrays.copyOf(instVis, next);
		}
		instX[idx] = x;
		instY[idx] = y;
		instZ[idx] = z;
		instVis[idx] = vis;
		instCount = idx + 1;
		return idx;
	}

	private void clearFading() {
		if (fadingCount > 0) {
			java.util.Arrays.fill(fadingSections, 0, fadingCount, null);
			fadingCount = 0;
		}
	}

	private void trackFading(SectionRenderDispatcher.RenderSection section, int instIdx) {
		int n = fadingCount;
		if (n == fadingSections.length) {
			int next = n * 2;
			fadingSections = java.util.Arrays.copyOf(fadingSections, next);
			fadingIndices = java.util.Arrays.copyOf(fadingIndices, next);
		}
		fadingSections[n] = section;
		fadingIndices[n] = instIdx;
		fadingCount = n + 1;
	}

	private void clearMeshFading() {
		visibilityBatch.clear();
		if (meshFadingCount > 0) {
			java.util.Arrays.fill(meshFadingSections, 0, meshFadingCount, null);
			java.util.Arrays.fill(meshFadingHandles, 0, meshFadingCount, null);
			meshFadingCount = 0;
		}
	}

	private void trackMeshFading(SectionRenderDispatcher.RenderSection section, VulkanMeshSectionHandle handle) {
		int n = meshFadingCount;
		if (n == meshFadingSections.length) {
			int next = n * 2;
			meshFadingSections = java.util.Arrays.copyOf(meshFadingSections, next);
			meshFadingHandles = java.util.Arrays.copyOf(meshFadingHandles, next);
		}
		meshFadingSections[n] = section;
		meshFadingHandles[n] = handle;
		meshFadingCount = n + 1;
	}
}
