package com.ephemera.mixin.client.terrain;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.core.pacing.FrameBudgetPacer;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.ephemera.render.terrain.SectionUpdateTrackerFrameCache;
import com.ephemera.render.terrain.TerrainTopology;
import com.ephemera.render.terrain.vulkan.VulkanMeshTerrainEngine;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import it.unimi.dsi.fastutil.longs.LongCollection;
import it.unimi.dsi.fastutil.longs.LongConsumer;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectIterators;
import it.unimi.dsi.fastutil.objects.ObjectListIterator;
import net.minecraft.client.Camera;
import net.minecraft.client.SectionUpdateTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import com.ephemera.render.terrain.FlatGraphAccess;
import com.ephemera.render.terrain.TerrainUploadQueue;
import com.ephemera.render.terrain.RegionSnapshotCache;
import net.minecraft.client.renderer.chunk.RenderRegionCache;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.renderer.state.level.ChunkLoadingRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Two complementary optimizations for the {@code sectionUpdates} loop in {@link LevelExtractor#extract}:
 * <ol>
 *   <li><b>O(1) steady-frame skip</b>: when no {@code SectionDirtyState} has become dirty and
 *       {@code visibleSections} is unchanged since the last clean scan, skips both
 *       {@code new RenderRegionCache()} and the 2,000+ element {@code visibleSections} walk.</li>
 *   <li><b>Unified single-deadline streaming cap</b>: shares one per-frame deadline with terrain
 *       mesh uploads via {@link EphemeraPacerRuntime#currentStreamingDeadlineNs()}, prioritizing
 *       player-driven block edits (unconditional bypass) and nearby sections ({@code <= 2} sections
 *       from camera) while preventing non-player snapshot bursts from blowing the frame budget.</li>
 * </ol>
 * Uses plain primitive instance fields (render-thread-only, non-reentrant) rather than MixinExtras
 * {@code @Share} local-ref wrappers so C2 inlines {@code budgetNonPlayerSectionSnapshots} cleanly
 * into {@code extract}'s hot visible-section loop with zero per-frame allocations.
 */
@Mixin(LevelExtractor.class)
abstract class LevelExtractorSectionUpdatesMixin {
	@Unique private static final int EPHEMERA$NEAR_SECTION_RADIUS = 2;
	@Unique private static final int EPHEMERA$FLIGHT_CONE_RADIUS = 4;
	@Unique private static final double EPHEMERA$FAST_FLIGHT_SPEED_BPS = 12.0;
	@Unique private static final double EPHEMERA$FLIGHT_CONE_COS = 0.6;
	@Unique private static final int EPHEMERA$NEAR_FLOOR_CAPPED = 2;
	@Unique private static final int EPHEMERA$NEAR_FLOOR_UNCAPPED = 4;
	@Unique private static final RenderRegionCache EPHEMERA$EMPTY_CACHE = new RenderRegionCache();

	@Shadow @Final private LevelRenderer levelRenderer;
	@Shadow private ClientLevel level;
	@Unique private long ephemera$lastLoaded, ephemera$lastFrontier, ephemera$loaded, ephemera$frontier;
	@Unique private long ephemera$expectedLoaded, ephemera$expectedFrontier;
	@Unique private RenderRegionCache ephemera$pooled;

	@Unique
	private long ephemera$frontierEpoch() {
		return (Object) levelRenderer.sectionOcclusionGraph() instanceof FlatGraphAccess access
			? access.ephemera$expectedChunksEpoch() : -1;
	}

	@Unique
	private boolean ephemera$epochsMatch() {
		return ephemera$frontier >= 0 && ephemera$loaded == TerrainTopology.loadedChunksEpoch()
			&& ephemera$frontier == ephemera$frontierEpoch();
	}
	@Shadow @Final private LevelRenderState levelRenderState;
	@Shadow private @Nullable SectionUpdateTracker sectionUpdateTracker;

	@Unique private @Nullable LongCollection ephemera$lastExpected;
	@Unique private int ephemera$lastExpectedSize = -1;
	@Unique private @Nullable LongOpenHashSet ephemera$lastAddedA;
	@Unique private @Nullable LongOpenHashSet ephemera$lastAddedB;
	@Unique private boolean ephemera$lastExpectedClean;

	@Unique private @Nullable SectionUpdateTracker ephemera$lastCleanTracker;
	@Unique private long ephemera$lastCleanDirtyEpoch = Long.MIN_VALUE;
	@Unique private long ephemera$lastCleanVisEpoch = Long.MIN_VALUE;
	@Unique private int ephemera$lastCleanVisSize = -1;
	// Content fingerprint of the visible list at the last clean scan; when the digest mixins are
	// applied it replaces the (vEpoch, vSize) check so rotation frames whose refilled list is
	// content-identical still skip the walk.
	@Unique private long ephemera$lastCleanDigest1;
	@Unique private long ephemera$lastCleanDigest2;
	@Unique private int ephemera$lastCleanDigestSize;

	@Unique private boolean ephemera$skipScan;
	@Unique private long ephemera$dirtyEpochBefore;
	@Unique private long ephemera$visEpochBefore;
	@Unique private int ephemera$visSizeBefore;
	@Unique private boolean ephemera$sawDirty;
	@Unique private boolean ephemera$streamingBudgetActive;
	@Unique private boolean ephemera$nonPlayerBudgetExhausted;
	@Unique private @Nullable FrameBudgetPacer ephemera$frameBudget;
	@Unique private boolean ephemera$reserveUploadSlice;
	@Unique private int ephemera$nearPriorityFloor;
	@Unique private int ephemera$camSectionX;
	@Unique private int ephemera$camSectionY;
	@Unique private int ephemera$camSectionZ;
	@Unique private double ephemera$prevCamX;
	@Unique private double ephemera$prevCamY;
	@Unique private double ephemera$prevCamZ;
	@Unique private long ephemera$prevCamNs;
	@Unique private boolean ephemera$fastFlightActive;
	@Unique private double ephemera$flightDirX;
	@Unique private double ephemera$flightDirY;
	@Unique private double ephemera$flightDirZ;
	// Lazily allocated real region cache: vanilla allocates one per extract call, but only the
	// first dirty section's createRegion ever uses it, so clean frames (including rotation frames
	// whose walk still runs) need no allocation at all. Lives exactly one extract call.
	@Unique private @Nullable RenderRegionCache ephemera$realRegionCache;
	// Single-pass dirty-only scratch list collected during checkCleanAndSkipCacheAlloc so vanilla's
	// visibleSections loop iterates only the dirty subset (never double-walking clean sections).
	@Unique private final ObjectArrayList<SectionRenderDispatcher.RenderSection> ephemera$dirtyScratch =
		new ObjectArrayList<>();
	@Unique private boolean ephemera$useDirtyScratch;

	// Vanilla drops its tracker here; drop ours too so a disconnected world's per-section dirty
	// state is not pinned until the next world's first extract. Only compared by identity, so
	// clearing it just forces one full walk, which a new tracker forces anyway.
	@Inject(method = {"setLevel", "allChanged"}, at = @At("HEAD"))
	private void ephemera$forgetCleanTrackerOnReset(CallbackInfo ci) {
		this.ephemera$lastCleanTracker = null;
		this.ephemera$prevCamNs = 0L;
		this.ephemera$fastFlightActive = false;
		this.ephemera$lastExpected = null;
		this.ephemera$lastExpectedSize = -1;
		this.ephemera$lastAddedA = null;
		this.ephemera$lastAddedB = null;
		this.ephemera$lastExpectedClean = false;
	}

	/**
	 * Avoids scanning every frontier chunk in {@code SectionOcclusionGraph.sectionsWaitingForChunkLoads}
	 * on steady frames when no new chunks loaded and the graph/storage have not changed (particularly
	 * heavy on multiplayer servers where server view-distance is smaller than client render distance).
	 * When a few chunks just loaded, probes only {@code addedLoadedChunks} against {@code expected}.
	 */
	@WrapOperation(
		method = "extract",
		at = @At(
			value = "INVOKE",
			target = "Lit/unimi/dsi/fastutil/longs/LongCollection;forEach(Lit/unimi/dsi/fastutil/longs/LongConsumer;)V"
		),
		require = 1
	)
	private void ephemera$skipCleanExpectedChunksScan(
		LongCollection expected,
		LongConsumer action,
		Operation<Void> original
	) {
		if (!EphemeraCommon.config().terrainFastFrustumAndGrid) {
			original.call(expected, action);
			return;
		}
		long loaded = TerrainTopology.loadedChunksEpoch(), frontier = ephemera$frontierEpoch();
		boolean stable = frontier >= 0 && frontier == ephemera$expectedFrontier && loaded == ephemera$expectedLoaded;
		ephemera$expectedLoaded = loaded;
		ephemera$expectedFrontier = frontier;
		int size = expected.size();
		if (size == 0) {
			this.ephemera$lastExpected = expected;
			this.ephemera$lastExpectedSize = 0;
			this.ephemera$lastExpectedClean = true;
			return;
		}
		ChunkLoadingRenderState loading = this.levelRenderState.chunkLoadingRenderState;
		LongOpenHashSet added = loading.addedLoadedChunks;
		boolean sameStorage = added == this.ephemera$lastAddedA || added == this.ephemera$lastAddedB;
		if (stable && this.ephemera$lastExpectedClean
			&& expected == this.ephemera$lastExpected
			&& size == this.ephemera$lastExpectedSize
			&& sameStorage) {
			if (added.isEmpty()) {
				return;
			}
			if (expected instanceof LongSet expectedSet && added.size() < size) {
				LongIterator it = added.iterator();
				while (it.hasNext()) {
					long chunkPos = it.nextLong();
					if (expectedSet.contains(chunkPos)) {
						action.accept(chunkPos);
					}
				}
				this.ephemera$lastExpectedClean = loading.loadedExpectedChunks.isEmpty();
				return;
			}
		}
		original.call(expected, action);
		this.ephemera$lastExpected = expected;
		this.ephemera$lastExpectedSize = size;
		if (!sameStorage) {
			if (this.ephemera$lastAddedA == null) {
				this.ephemera$lastAddedA = added;
			} else if (this.ephemera$lastAddedB == null) {
				this.ephemera$lastAddedB = added;
			} else {
				// Storage was replaced (e.g. updateViewRadius): reset both double-buffer slots.
				this.ephemera$lastAddedA = added;
				this.ephemera$lastAddedB = null;
			}
		}
		this.ephemera$lastExpectedClean = loading.loadedExpectedChunks.isEmpty();
	}

	@Unique private static volatile boolean ephemera$digestConfirmed;

	@Unique
	private static boolean ephemera$digestActive() {
		// Both contributors must be applied: the digest mixin maintains the rolling hashes and
		// TerrainLevelRendererChunkBatchMixin resets them at every clearVisibleSections. Once
		// confirmed applied, avoid repeated map lookups while preserving failure checks.
		if (ephemera$digestConfirmed) {
			return !MixinHealth.hasFailed("SectionOcclusionGraphDigestMixin");
		}
		boolean ready = MixinHealth.isApplied("SectionOcclusionGraphDigestMixin")
			&& MixinHealth.isApplied("TerrainLevelRendererChunkBatchMixin")
			&& !MixinHealth.hasFailed("SectionOcclusionGraphDigestMixin");
		if (ready) {
			ephemera$digestConfirmed = true;
		}
		return ready;
	}

	@WrapOperation(
		method = "extract",
		at = @At(value = "NEW", target = "()Lnet/minecraft/client/renderer/chunk/RenderRegionCache;")
	)
	private RenderRegionCache ephemera$checkCleanAndSkipCacheAlloc(
		Operation<RenderRegionCache> original,
		@Local(argsOnly = true) Camera camera
	) {
		if (camera != null) TerrainUploadQueue.updateCamera(camera);
		ephemera$loaded = TerrainTopology.loadedChunksEpoch();
		ephemera$frontier = ephemera$frontierEpoch();
		long dEpoch = TerrainTopology.dirtySections();
		long vEpoch = TerrainTopology.visibleSections();
		ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleList = this.levelRenderer.visibleSections();
		int vSize = visibleList.size();
		this.ephemera$dirtyEpochBefore = dEpoch;
		this.ephemera$visEpochBefore = vEpoch;
		this.ephemera$visSizeBefore = vSize;
		this.ephemera$sawDirty = false;
		this.ephemera$nonPlayerBudgetExhausted = false;
		// The cache and dirty scratch list are per-extract-call state; drop last call's references.
		this.ephemera$realRegionCache = null;
		this.ephemera$dirtyScratch.clear();
		this.ephemera$useDirtyScratch = false;

		boolean digestActive = ephemera$digestActive();
		boolean cleanList = digestActive
			? TerrainTopology.visibleSectionsDigest1 == this.ephemera$lastCleanDigest1
				&& TerrainTopology.visibleSectionsDigest2 == this.ephemera$lastCleanDigest2
				&& TerrainTopology.visibleSectionsDigestSize == this.ephemera$lastCleanDigestSize
				&& TerrainTopology.visibleSectionsDigestSize == vSize
			: vEpoch == this.ephemera$lastCleanVisEpoch && vSize == this.ephemera$lastCleanVisSize;
		if (EphemeraCommon.config().terrainFastFrustumAndGrid && this.sectionUpdateTracker != null) {
			if (this.sectionUpdateTracker == this.ephemera$lastCleanTracker
				&& ephemera$frontier >= 0 && ephemera$frontier == ephemera$lastFrontier
				&& ephemera$loaded == ephemera$lastLoaded
				&& dEpoch == this.ephemera$lastCleanDirtyEpoch
				&& cleanList) {
				this.ephemera$skipScan = true;
				this.ephemera$streamingBudgetActive = false;
				this.ephemera$frameBudget = null;
				return EPHEMERA$EMPTY_CACHE;
			}
			// Single-pass register-hoisted scan over visibleSections.elements(): collects only
			// dirty sections in exact visibleSections order. If empty, skips beginExtractFrame,
			// streaming budget setup, and vanilla's loop entirely; if non-empty, vanilla's loop
			// iterates only the dirty subset (eliminating the double-walk on dirty/border frames).
			if (this.sectionUpdateTracker instanceof SectionUpdateTrackerFrameCache fc
				&& fc.ephemera$collectDirtyVisible(this.levelRenderer.viewArea(), visibleList.elements(),
					vSize, this.ephemera$dirtyScratch)) {
				if (this.ephemera$dirtyScratch.isEmpty()) {
					this.ephemera$skipScan = true;
					this.ephemera$streamingBudgetActive = false;
					this.ephemera$frameBudget = null;
					if (ephemera$epochsMatch() && TerrainTopology.dirtySections() == dEpoch) {
						ephemera$lastLoaded = ephemera$loaded;
						ephemera$lastFrontier = ephemera$frontier;
						this.ephemera$lastCleanTracker = this.sectionUpdateTracker;
						this.ephemera$lastCleanDirtyEpoch = dEpoch;
						this.ephemera$lastCleanVisEpoch = vEpoch;
						this.ephemera$lastCleanVisSize = vSize;
						this.ephemera$lastCleanDigest1 = TerrainTopology.visibleSectionsDigest1;
						this.ephemera$lastCleanDigest2 = TerrainTopology.visibleSectionsDigest2;
						this.ephemera$lastCleanDigestSize = TerrainTopology.visibleSectionsDigestSize;
					} else {
						this.ephemera$lastCleanTracker = null;
					}
					return EPHEMERA$EMPTY_CACHE;
				}
				this.ephemera$useDirtyScratch = true;
			}
		}
		this.ephemera$skipScan = false;
		if (this.sectionUpdateTracker instanceof SectionUpdateTrackerFrameCache frameCache) {
			frameCache.ephemera$beginExtractFrame();
		}

		BlockPos camPos = camera != null ? camera.blockPosition() : BlockPos.ZERO;
		this.ephemera$camSectionX = SectionPos.blockToSectionCoord(camPos.getX());
		this.ephemera$camSectionY = SectionPos.blockToSectionCoord(camPos.getY());
		this.ephemera$camSectionZ = SectionPos.blockToSectionCoord(camPos.getZ());
		this.ephemera$fastFlightActive = false;
		if (camera != null) {
			var pos = camera.position();
			long nowNs = System.nanoTime();
			long prevNs = this.ephemera$prevCamNs;
			if (prevNs != 0L) {
				long dtNs = nowNs - prevNs;
				if (dtNs > 100_000L && dtNs < 500_000_000L) {
					double vx = pos.x - this.ephemera$prevCamX;
					double vy = pos.y - this.ephemera$prevCamY;
					double vz = pos.z - this.ephemera$prevCamZ;
					double distSq = vx * vx + vy * vy + vz * vz;
					double minDist = EPHEMERA$FAST_FLIGHT_SPEED_BPS * (dtNs * 1.0e-9);
					if (distSq > minDist * minDist && distSq < 10_000.0) {
						double invDist = 1.0 / Math.sqrt(distSq);
						this.ephemera$flightDirX = vx * invDist;
						this.ephemera$flightDirY = vy * invDist;
						this.ephemera$flightDirZ = vz * invDist;
						this.ephemera$fastFlightActive = true;
					}
				}
			}
			this.ephemera$prevCamX = pos.x;
			this.ephemera$prevCamY = pos.y;
			this.ephemera$prevCamZ = pos.z;
			this.ephemera$prevCamNs = nowNs;
		}

		if (EphemeraPacerRuntime.beginFrameStreamingBudget()) {
			FrameBudgetPacer pacer = EphemeraPacerRuntime.budget();
			this.ephemera$frameBudget = pacer;
			this.ephemera$streamingBudgetActive = true;
			this.ephemera$reserveUploadSlice = pacer.reserveUploadSlice(VulkanMeshTerrainEngine.get().isAvailable());
			int cappedFps = pacer.effectiveTargetFps();
			this.ephemera$nearPriorityFloor = pacer.sharingOptionalWork() && EphemeraPacerRuntime.frameHadGameTick()
				? 1 : cappedFps > 0 ? EPHEMERA$NEAR_FLOOR_CAPPED : EPHEMERA$NEAR_FLOOR_UNCAPPED;
		} else {
			this.ephemera$frameBudget = null;
			this.ephemera$streamingBudgetActive = false;
			this.ephemera$reserveUploadSlice = false;
			this.ephemera$nearPriorityFloor = EPHEMERA$NEAR_FLOOR_UNCAPPED;
		}
		// No cache allocation here: it happens lazily on the first dirty section's createRegion.
		return EPHEMERA$EMPTY_CACHE;
	}

	@SuppressWarnings({"rawtypes", "unchecked"})
	@WrapOperation(
		method = "extract",
		at = @At(
			value = "INVOKE",
			target = "Lit/unimi/dsi/fastutil/objects/ObjectArrayList;iterator()Lit/unimi/dsi/fastutil/objects/ObjectListIterator;"
		)
	)
	private ObjectListIterator ephemera$skipCleanVisibleWalk(ObjectArrayList list, Operation<ObjectListIterator> original) {
		if (this.ephemera$skipScan) {
			return ObjectIterators.EMPTY_ITERATOR;
		}
		if (this.ephemera$useDirtyScratch && list == this.levelRenderer.visibleSections()) {
			return this.ephemera$dirtyScratch.iterator();
		}
		return original.call(list);
	}

	@WrapOperation(
		method = "extract",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/chunk/RenderRegionCache;createRegion(Lnet/minecraft/client/multiplayer/ClientLevel;J)Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;"
		)
	)
	private RenderSectionRegion ephemera$trackRegionSnapshot(
		RenderRegionCache cache,
		ClientLevel level,
		long sectionNode,
		Operation<RenderSectionRegion> original
	) {
		if (cache == EPHEMERA$EMPTY_CACHE) {
			// First dirty section this frame: allocate the real cache now (clean frames never do).
			cache = this.ephemera$realRegionCache;
			if (cache == null) {
				cache = ephemera$pooled;
				if (cache == null) cache = new RenderRegionCache();
				if ((Object) cache instanceof RegionSnapshotCache snapshots) {
					ephemera$pooled = cache;
					snapshots.ephemera$clearCopies();
				}
				this.ephemera$realRegionCache = cache;
			}
		}
		if (!this.ephemera$streamingBudgetActive) {
			return original.call(cache, level, sectionNode);
		}
		long t0 = System.nanoTime();
		RenderSectionRegion region = original.call(cache, level, sectionNode);
		FrameBudgetPacer pacer = this.ephemera$frameBudget;
		long end = System.nanoTime();
		(pacer != null ? pacer : EphemeraPacerRuntime.budget()).recordStreamingWork(t0, end);
		if (FrameStallDiagnostics.isEnabled()) FrameStallDiagnostics.addRegionSnapshotNs(end - t0);
		return region;
	}

	@ModifyExpressionValue(
		method = "extract",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/SectionUpdateTracker$SectionDirtyState;isDirty()Z")
	)
	private boolean ephemera$budgetNonPlayerSectionSnapshots(
		boolean dirty,
		@Local SectionRenderDispatcher.RenderSection section,
		@Local SectionUpdateTracker.SectionDirtyState state
	) {
		if (!dirty) {
			return false;
		}
		if (section.getSectionMesh() == CompiledSectionMesh.UNCOMPILED && sectionUpdateTracker != null
			&& !sectionUpdateTracker.hasAllNeighbors(level, section.getSectionNode())) return false;
		this.ephemera$sawDirty = true;
		if (!this.ephemera$streamingBudgetActive || state.isDirtyFromPlayer()) {
			return true;
		}
		FrameBudgetPacer pacer = this.ephemera$frameBudget;
		if (pacer == null) {
			pacer = this.ephemera$frameBudget = EphemeraPacerRuntime.budget();
		}
		if (this.ephemera$nonPlayerBudgetExhausted || pacer.drainingStaging()) {
			pacer.recordSnapshotThrottled();
			return false;
		}
		if (pacer.hasSnapshotStreamingHeadroom(this.ephemera$reserveUploadSlice)) {
			return true;
		}
		long node = section.getSectionNode();
		int dx = SectionPos.x(node) - this.ephemera$camSectionX;
		int dy = SectionPos.y(node) - this.ephemera$camSectionY;
		int dz = SectionPos.z(node) - this.ephemera$camSectionZ;
		boolean nearby = Math.abs(dx) <= EPHEMERA$NEAR_SECTION_RADIUS
			&& Math.abs(dy) <= EPHEMERA$NEAR_SECTION_RADIUS
			&& Math.abs(dz) <= EPHEMERA$NEAR_SECTION_RADIUS;
		if (!nearby && this.ephemera$fastFlightActive
			&& Math.abs(dx) <= EPHEMERA$FLIGHT_CONE_RADIUS
			&& Math.abs(dy) <= EPHEMERA$FLIGHT_CONE_RADIUS
			&& Math.abs(dz) <= EPHEMERA$FLIGHT_CONE_RADIUS) {
			double dot = dx * this.ephemera$flightDirX + dy * this.ephemera$flightDirY + dz * this.ephemera$flightDirZ;
			if (dot > 0.0) {
				double distSq = (double) dx * dx + (double) dy * dy + (double) dz * dz;
				nearby = dot * dot > (EPHEMERA$FLIGHT_CONE_COS * EPHEMERA$FLIGHT_CONE_COS) * distSq;
			}
		}
		int floor = nearby ? this.ephemera$nearPriorityFloor : 1;
		boolean allowed = pacer.allowSnapshotStreamingWork(floor, this.ephemera$reserveUploadSlice);
		if (!allowed && pacer.isSnapshotBudgetExhausted(this.ephemera$nearPriorityFloor, this.ephemera$reserveUploadSlice)) {
			this.ephemera$nonPlayerBudgetExhausted = true;
		}
		return allowed;
	}

	@Inject(
		method = "extract",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/extract/LevelExtractor;extractVisibleEntities(Lnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/culling/Frustum;Lnet/minecraft/client/DeltaTracker;Lnet/minecraft/client/renderer/state/level/LevelRenderState;)V")
	)
	private void ephemera$recordCleanScan(CallbackInfo ci) {
		if ((Object) ephemera$realRegionCache instanceof RegionSnapshotCache snapshots) snapshots.ephemera$clearCopies();
		this.ephemera$realRegionCache = null;
		this.ephemera$dirtyScratch.clear();
		this.ephemera$useDirtyScratch = false;
		if (this.sectionUpdateTracker instanceof SectionUpdateTrackerFrameCache frameCache) {
			frameCache.ephemera$endExtractFrame();
		}
		if (this.ephemera$skipScan) {
			return;
		}
		if (!this.ephemera$sawDirty && ephemera$epochsMatch() && TerrainTopology.dirtySections() == this.ephemera$dirtyEpochBefore) {
			ephemera$lastLoaded = ephemera$loaded;
			ephemera$lastFrontier = ephemera$frontier;
			this.ephemera$lastCleanTracker = this.sectionUpdateTracker;
			this.ephemera$lastCleanDirtyEpoch = this.ephemera$dirtyEpochBefore;
			this.ephemera$lastCleanVisEpoch = this.ephemera$visEpochBefore;
			this.ephemera$lastCleanVisSize = this.ephemera$visSizeBefore;
			this.ephemera$lastCleanDigest1 = TerrainTopology.visibleSectionsDigest1;
			this.ephemera$lastCleanDigest2 = TerrainTopology.visibleSectionsDigest2;
			this.ephemera$lastCleanDigestSize = TerrainTopology.visibleSectionsDigestSize;
		} else {
			this.ephemera$lastCleanTracker = null;
		}
	}
}
