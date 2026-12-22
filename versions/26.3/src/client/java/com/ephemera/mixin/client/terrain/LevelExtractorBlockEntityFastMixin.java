package com.ephemera.mixin.client.terrain;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.culling.RenderStatePool;
import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.core.visuals.ChunkFadeMath;
import com.ephemera.render.culling.DormantBlockEntityFilter;
import com.ephemera.render.instancing.StillModels;
import com.ephemera.render.terrain.SectionMeshSwapHook;
import com.ephemera.render.terrain.TerrainTopology;
import com.ephemera.visuals.VisualsRuntime;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.vertex.PoseStack;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.SortedSet;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.BlockDestructionProgress;
import net.minecraft.util.Util;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eliminates per-frame {@code PoseStack} / {@code ObjectListIterator} allocations and thousands of
 * {@code RenderSection} cache misses in 26.3 {@link LevelExtractor#extractVisibleBlockEntities} by
 * caching the compact subset of visible sections that carry renderable block entities, validated
 * against pre-scan {@link TerrainTopology#blockEntityMeshes()}, visible-section epoch/digest, and
 * O(k) live section-identity checks.
 */
@Mixin(LevelExtractor.class)
public abstract class LevelExtractorBlockEntityFastMixin {
	@Shadow @Final private Minecraft minecraft;
	@Shadow @Final private LevelRenderer levelRenderer;
	@Shadow private ClientLevel level;

	@Unique private static final boolean EPHEMERA$SWAP_HOOK =
		SectionMeshSwapHook.class.isAssignableFrom(SectionRenderDispatcher.RenderSection.class);

	@Unique private final PoseStack ephemera$crumblingPoseStack = new PoseStack();
	@Unique private long ephemera$lastKnownNowMs;
	@Unique private long ephemera$lastSyncNanos;

	@Unique private SectionRenderDispatcher.RenderSection[] ephemera$beSections = new SectionRenderDispatcher.RenderSection[32];
	@Unique private int[] ephemera$beIndices = new int[32];
	@Unique private int ephemera$beCount;
	@Unique private boolean ephemera$beCacheValid;
	@Unique private ClientLevel ephemera$lastLevel;
	@Unique private Object ephemera$lastVisList;
	@Unique private int ephemera$lastVisSize = -1;
	@Unique private long ephemera$lastVisEpoch = Long.MIN_VALUE;
	@Unique private long ephemera$lastBeEpoch = Long.MIN_VALUE;
	@Unique private long ephemera$lastDigest1;
	@Unique private long ephemera$lastDigest2;

	@Inject(method = {"setLevel", "allChanged"}, at = @At("HEAD"))
	private void ephemera$invalidateBeCacheOnReset(CallbackInfo ci) {
		DormantBlockEntityFilter.invalidate();
		StillModels.invalidate();
		ephemera$clearBeCache();
	}

	@Unique
	private void ephemera$clearBeCache() {
		if (ephemera$beCount > 0) {
			Arrays.fill(ephemera$beSections, 0, ephemera$beCount, null);
			ephemera$beCount = 0;
		}
		ephemera$beCacheValid = false;
		ephemera$lastLevel = null;
		ephemera$lastVisList = null;
		ephemera$lastVisSize = -1;
	}

	@Unique private static boolean ephemera$healthResolved;
	@Unique private static boolean ephemera$canCacheSections;
	@Unique private static boolean ephemera$digestApplied;

	@Unique
	private static void ephemera$resolveHealth() {
		ephemera$canCacheSections = EPHEMERA$SWAP_HOOK && MixinHealth.isApplied("TerrainLevelRendererChunkBatchMixin");
		ephemera$digestApplied = MixinHealth.isApplied("SectionOcclusionGraphDigestMixin");
		ephemera$healthResolved = true;
	}

	@Unique
	private static boolean ephemera$canCacheBeSections() {
		if (!ephemera$healthResolved) {
			ephemera$resolveHealth();
		}
		return ephemera$canCacheSections;
	}

	@Unique
	private static boolean ephemera$digestActive() {
		if (!ephemera$healthResolved) {
			ephemera$resolveHealth();
		}
		return ephemera$digestApplied && !MixinHealth.hasFailed("SectionOcclusionGraphDigestMixin");
	}

	@WrapMethod(method = "extractVisibleBlockEntities")
	private void ephemera$extractVisibleBlockEntities(
		Camera camera,
		float partialTick,
		LevelRenderState levelRenderState,
		Operation<Void> original
	) {
		StillModels.Frame still = StillModels.frame(levelRenderState);
		if (!EphemeraCommon.config().terrainFastFrustumAndGrid) {
			still.clear();
			ephemera$clearBeCache();
			original.call(camera, partialTick, levelRenderState);
			return;
		}
		// This replacement skips the vanilla body's HEAD/RETURN injections.
		still.begin(camera.position(), partialTick, this.level.getGameTime());
		RenderStatePool.beginBlockEntityExtract();
		try {
			ephemera$extractPooledBlockEntities(camera, partialTick, levelRenderState);
		} finally {
			RenderStatePool.endBlockEntityExtract();
		}
	}

	@Unique
	private void ephemera$extractPooledBlockEntities(Camera camera, float partialTick, LevelRenderState levelRenderState) {
		Vec3 camPos = camera.position();
		double camX = camPos.x();
		double camY = camPos.y();
		double camZ = camPos.z();
		ObjectArrayList<SectionRenderDispatcher.RenderSection> visible = this.levelRenderer.visibleSections();
		Object[] elements = visible.elements();
		int size = visible.size();
		boolean useHook = EPHEMERA$SWAP_HOOK;
		BlockEntityRenderDispatcher dispatcher = this.levelRenderer.blockEntityRenderDispatcher();
		List<BlockEntityRenderState> outStates = levelRenderState.blockEntityRenderStates;
		Long2ObjectMap<SortedSet<BlockDestructionProgress>> destruction = this.level.destructionProgress();
		boolean hasDestruction = !destruction.isEmpty();
		long vanillaFadeMs = Util.toMillis(this.minecraft.options.chunkSectionFadeInTime().get());
		boolean smoothFade = VisualsRuntime.smoothChunkFade();
		long effectiveFadeMs = vanillaFadeMs;
		if (effectiveFadeMs > 0L && smoothFade) {
			long configured = ChunkFadeMath.fadeDurationMs(VisualsRuntime.cfg().visualChunkFadeDurationSeconds);
			if (configured > 0L) {
				effectiveFadeMs = configured;
			}
		}
		long now = 0L;

		if (ephemera$canCacheBeSections()) {
			// Read in-flight counter BEFORE epoch so any publish completed prior to inFlight == 0
			// is guaranteed to be visible in beEpochBefore; an active publish falls back to a live scan.
			int inFlightBefore = TerrainTopology.blockEntityPublishInFlight();
			long beEpochBefore = TerrainTopology.blockEntityMeshes();
			if (inFlightBefore != 0) {
				ephemera$clearBeCache();
				for (int i = 0; i < size; i++) {
					SectionRenderDispatcher.RenderSection section = (SectionRenderDispatcher.RenderSection) elements[i];
					now = ephemera$extractSectionBlockEntities(
						section, true, now, vanillaFadeMs, effectiveFadeMs, smoothFade,
						camX, camY, camZ, partialTick, dispatcher, levelRenderState, destruction, hasDestruction
					);
				}
			} else {
				long visEpoch = TerrainTopology.visibleSections();
				boolean digestActive = ephemera$digestActive();
				long d1 = TerrainTopology.visibleSectionsDigest1;
				long d2 = TerrainTopology.visibleSectionsDigest2;
				int dSize = TerrainTopology.visibleSectionsDigestSize;

				boolean listKeyMatch = digestActive
					? (dSize == size && d1 == ephemera$lastDigest1 && d2 == ephemera$lastDigest2)
					: (visEpoch == ephemera$lastVisEpoch);
				boolean hit = ephemera$beCacheValid
					&& this.level == ephemera$lastLevel
					&& visible == ephemera$lastVisList
					&& size == ephemera$lastVisSize
					&& beEpochBefore == ephemera$lastBeEpoch
					&& listKeyMatch;
				boolean useCached = false;
				boolean liveFallback = false;
				if (hit) {
					SectionRenderDispatcher.RenderSection[] cached = ephemera$beSections;
					int[] indices = ephemera$beIndices;
					int cnt = ephemera$beCount;
					for (int k = 0; k < cnt; k++) {
						int idx = indices[k];
						if (idx >= size || elements[idx] != cached[k]) {
							hit = false;
							break;
						}
					}
					if (hit) {
						if (TerrainTopology.blockEntityPublishInFlight() == 0
								&& TerrainTopology.blockEntityMeshes() == beEpochBefore) {
							useCached = true;
						} else {
							ephemera$clearBeCache();
							liveFallback = true;
						}
					}
				}
				if (!hit && !liveFallback) {
					int prevCount = ephemera$beCount;
					int nextCount = 0;
					SectionRenderDispatcher.RenderSection[] cached = ephemera$beSections;
					int[] indices = ephemera$beIndices;
					for (int i = 0; i < size; i++) {
						SectionRenderDispatcher.RenderSection section = (SectionRenderDispatcher.RenderSection) elements[i];
						if (((SectionMeshSwapHook) section).ephemera$hasBlockEntities()) {
							if (nextCount == cached.length) {
								int newCap = cached.length << 1;
								cached = Arrays.copyOf(cached, newCap);
								indices = Arrays.copyOf(indices, newCap);
								ephemera$beSections = cached;
								ephemera$beIndices = indices;
							}
							cached[nextCount] = section;
							indices[nextCount] = i;
							nextCount++;
						}
					}
					if (nextCount < prevCount) {
						Arrays.fill(cached, nextCount, prevCount, null);
					}
					ephemera$beCount = nextCount;
					boolean cleanScan = TerrainTopology.blockEntityPublishInFlight() == 0
						&& TerrainTopology.blockEntityMeshes() == beEpochBefore;
					if (cleanScan) {
						ephemera$lastLevel = this.level;
						ephemera$lastVisList = visible;
						ephemera$lastVisSize = size;
						ephemera$lastVisEpoch = visEpoch;
						ephemera$lastBeEpoch = beEpochBefore;
						ephemera$lastDigest1 = d1;
						ephemera$lastDigest2 = d2;
						ephemera$beCacheValid = true;
						useCached = true;
					} else {
						ephemera$clearBeCache();
					}
				}
				if (useCached) {
					SectionRenderDispatcher.RenderSection[] cached = ephemera$beSections;
					int cnt = ephemera$beCount;
					for (int k = 0; k < cnt; k++) {
						now = ephemera$extractSectionBlockEntities(
							cached[k], true, now, vanillaFadeMs, effectiveFadeMs, smoothFade,
							camX, camY, camZ, partialTick, dispatcher, levelRenderState, destruction, hasDestruction
						);
					}
				} else {
					for (int i = 0; i < size; i++) {
						SectionRenderDispatcher.RenderSection section = (SectionRenderDispatcher.RenderSection) elements[i];
						now = ephemera$extractSectionBlockEntities(
							section, true, now, vanillaFadeMs, effectiveFadeMs, smoothFade,
							camX, camY, camZ, partialTick, dispatcher, levelRenderState, destruction, hasDestruction
						);
					}
				}
			}
		} else {
			ephemera$clearBeCache();
			for (int i = 0; i < size; i++) {
				SectionRenderDispatcher.RenderSection section = (SectionRenderDispatcher.RenderSection) elements[i];
				now = ephemera$extractSectionBlockEntities(
					section, useHook, now, vanillaFadeMs, effectiveFadeMs, smoothFade,
					camX, camY, camZ, partialTick, dispatcher, levelRenderState, destruction, hasDestruction
				);
			}
		}

		Set<BlockEntity> globalEntities = this.level.getGloballyRenderedBlockEntities();
		if (!globalEntities.isEmpty()) {
			Iterator<BlockEntity> it = globalEntities.iterator();
			while (it.hasNext()) {
				BlockEntity be = it.next();
				if (be.isRemoved()) {
					it.remove();
				} else {
					BlockEntityRenderState state = dispatcher.tryExtractRenderState(be, partialTick, null, true);
					if (state != null) {
						outStates.add(state);
					}
				}
			}
		}
	}

	@Unique
	private long ephemera$extractSectionBlockEntities(
		SectionRenderDispatcher.RenderSection section,
		boolean useHook,
		long now,
		long vanillaFadeMs,
		long effectiveFadeMs,
		boolean smoothFade,
		double camX,
		double camY,
		double camZ,
		float partialTick,
		BlockEntityRenderDispatcher dispatcher,
		LevelRenderState levelRenderState,
		Long2ObjectMap<SortedSet<BlockDestructionProgress>> destruction,
		boolean hasDestruction
	) {
		List<BlockEntity> blockEntities = section.getSectionMesh().getRenderableBlockEntities();
		int beCount = blockEntities.size();
		if (beCount == 0) {
			return now;
		}
		if (effectiveFadeMs > 0L) {
			if (now == 0L) {
				long nanoNow = System.nanoTime();
				if (this.ephemera$lastSyncNanos == 0L || (nanoNow - this.ephemera$lastSyncNanos) >= 1_000_000L) {
					this.ephemera$lastKnownNowMs = Util.getMillis();
					this.ephemera$lastSyncNanos = nanoNow;
				}
				now = this.ephemera$lastKnownNowMs;
			}
			if (useHook) {
				if (((SectionMeshSwapHook) section).ephemera$visibility(now, effectiveFadeMs, smoothFade) < 0.3f) {
					return now;
				}
			} else if (section.getVisibility(now, vanillaFadeMs) < 0.3f) {
				return now;
			}
		}
		List<BlockEntityRenderState> outStates = levelRenderState.blockEntityRenderStates;
		StillModels.Frame still = StillModels.frame(levelRenderState);
		for (int j = 0; j < beCount; j++) {
			BlockEntity blockEntity = blockEntities.get(j);
			if (!(hasDestruction && destruction.containsKey(blockEntity.getBlockPos().asLong())) && still.takes(blockEntity)
					|| DormantBlockEntityFilter.isDormantVanillaBrushable(blockEntity, dispatcher)) {
				continue;
			}
			ModelFeatureRenderer.CrumblingOverlay overlay = null;
			if (hasDestruction) {
				BlockPos pos = blockEntity.getBlockPos();
				SortedSet<BlockDestructionProgress> progressSet = destruction.get(pos.asLong());
				if (progressSet != null && !progressSet.isEmpty()) {
					PoseStack ps = this.ephemera$crumblingPoseStack;
					ps.pushPose();
					ps.translate((double) pos.getX() - camX, (double) pos.getY() - camY, (double) pos.getZ() - camZ);
					overlay = new ModelFeatureRenderer.CrumblingOverlay(progressSet.last().getProgress(), ps.last().copy());
					ps.popPose();
				}
			}
			BlockEntityRenderState state = dispatcher.tryExtractRenderState(blockEntity, partialTick, overlay, false);
			if (state != null && !still.keep(blockEntity, state, dispatcher, levelRenderState.cameraRenderState)) {
				outStates.add(state);
			}
		}
		return now;
	}
}
