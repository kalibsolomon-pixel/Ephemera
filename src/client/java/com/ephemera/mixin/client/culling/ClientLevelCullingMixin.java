package com.ephemera.mixin.client.culling;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.culling.EntityOcclusionManager;
import com.ephemera.render.culling.FastShadowCache;
import com.ephemera.render.culling.ParticleCullingManager;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import java.util.Deque;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Coordinates targeted occlusion invalidation and time-sliced {@link ClientLevel#pollLightUpdates()}
 * draining so mass light-queue spikes (teleports, chunk rebuild bursts, fast flight) never stall
 * the render thread by draining 1,000+ queued runnables in a single frame.
 */
@Mixin(ClientLevel.class)
public abstract class ClientLevelCullingMixin {
	@Unique private static final long EPHEMERA$LIGHT_DRAIN_MAX_NS = 1_200_000L; // 1.2 ms cap per frame
	@Unique private static final long EPHEMERA$LIGHT_DRAIN_HIGH_NS = 2_400_000L; // 2.4 ms cap under heavy backlog
	@Unique private static final long EPHEMERA$LIGHT_DRAIN_CRITICAL_NS = 4_000_000L; // 4.0 ms cap under extreme backlog
	@Unique private static final long EPHEMERA$LIGHT_INVALIDATE_INTERVAL_NS = 50_000_000L; // 20 Hz rate limit during sustained drains
	@Unique private static final int EPHEMERA$LIGHT_DRAIN_MIN_ITEMS = 16;

	@Unique private long ephemera$lastLightInvalidateNs;
	@Unique private boolean ephemera$lightInvalidateInit;

	@Shadow @Final private Deque<Runnable> lightUpdateQueue;

	@Inject(method = "setBlocksDirty", at = @At("HEAD"))
	private void ephemera$blocksDirty(BlockPos pos, BlockState oldState, BlockState newState, CallbackInfo ci) {
		if (oldState != newState) {
			FastShadowCache.bumpTerrainEpoch();
		}
		if (!EntityOcclusionManager.sameOcclusionOpacity(oldState, newState)) {
			EntityOcclusionManager.blockChanged(pos.getX(), pos.getY(), pos.getZ());
		}
	}

	@Inject(method = "sendBlockUpdated", at = @At("HEAD"))
	private void ephemera$blockUpdated(BlockPos pos, BlockState oldState, BlockState newState, int flags, CallbackInfo ci) {
		if (oldState != newState) {
			FastShadowCache.bumpTerrainEpoch();
		}
		if (!EntityOcclusionManager.sameOcclusionOpacity(oldState, newState)) {
			EntityOcclusionManager.blockChanged(pos.getX(), pos.getY(), pos.getZ());
		}
	}

	@Inject(method = "setServerVerifiedBlockState", at = @At("HEAD"))
	private void ephemera$serverBlockState(BlockPos pos, BlockState newState, int flags, CallbackInfo ci) {
		BlockState oldState = ((ClientLevel) (Object) this).getBlockState(pos);
		if (oldState != newState) {
			FastShadowCache.bumpTerrainEpoch();
		}
		if (!EntityOcclusionManager.sameOcclusionOpacity(oldState, newState)) {
			EntityOcclusionManager.blockChanged(pos.getX(), pos.getY(), pos.getZ());
		}
	}

	@Inject(method = "onChunkLoaded", at = @At("HEAD"))
	private void ephemera$chunkLoaded(ChunkPos pos, CallbackInfo ci) {
		FastShadowCache.bumpTerrainEpoch();
		FastShadowCache.bumpLightEpoch();
		ParticleCullingManager.invalidateLight();
		EntityOcclusionManager.chunkChanged(pos.x(), pos.z());
	}

	@Inject(method = "unload", at = @At("HEAD"))
	private void ephemera$chunkUnloaded(LevelChunk chunk, CallbackInfo ci) {
		FastShadowCache.bumpTerrainEpoch();
		FastShadowCache.bumpLightEpoch();
		ParticleCullingManager.invalidateLight();
		ChunkPos pos = chunk.getPos();
		EntityOcclusionManager.chunkChanged(pos.x(), pos.z());
	}

	@Inject(method = "pollLightUpdates", at = @At("HEAD"), cancellable = true)
	private void ephemera$pacedLightDrain(CallbackInfo ci) {
		int size = this.lightUpdateQueue.size();
		if (size == 0) {
			ci.cancel();
			return;
		}
		long startNs = System.nanoTime();
		var budget = EphemeraPacerRuntime.budget();
		boolean shared = budget.sharingOptionalWork();
		if (!EphemeraCommon.config().framePacerAdaptiveUploadBudget || (size <= 48 && !shared)) {
			ephemera$invalidateLightCaches(startNs, true);
			return;
		}
		// Vanilla drains the ENTIRE queue in one frame once size >= 1000 (causing 15-35 ms spikes).
		// Time-slice large bursts against the frame's streaming deadline, with smooth backlog
		// escalation so sustained multiplayer light storms can never accumulate unboundedly.
		long maxBudgetNs;
		int target;
		if (size >= 8192) {
			maxBudgetNs = EPHEMERA$LIGHT_DRAIN_CRITICAL_NS;
			target = Math.min(size, 1024);
		} else if (size >= 2048) {
			maxBudgetNs = EPHEMERA$LIGHT_DRAIN_HIGH_NS;
			target = Math.min(size, 512);
		} else if (size >= 1000) {
			maxBudgetNs = EPHEMERA$LIGHT_DRAIN_MAX_NS;
			target = Math.min(size, 256);
		} else {
			maxBudgetNs = EPHEMERA$LIGHT_DRAIN_MAX_NS;
			target = Math.max(EPHEMERA$LIGHT_DRAIN_MIN_ITEMS, size / 8);
		}
		long streamingDeadline = EphemeraPacerRuntime.peekStreamingDeadlineNs(startNs);
		if (shared) {
			// Escalate under sustained pressure, but preserve FIFO and charge the whole drain.
			long allowance = budget.remainingOptionalNs();
			if (size >= 2048) allowance = Math.max(allowance, size >= 8192 ? 800_000L : 400_000L);
			maxBudgetNs = Math.min(maxBudgetNs, allowance);
		}
		long deadlineNs = Math.min(startNs + maxBudgetNs, streamingDeadline);
		int done = 0;
		while (done < target) {
			Runnable r = this.lightUpdateQueue.poll();
			if (r == null) {
				break;
			}
			r.run();
			done++;
			if ((shared ? done == 1 || (done & 3) == 0 : done >= EPHEMERA$LIGHT_DRAIN_MIN_ITEMS && (done & 7) == 0)
				&& System.nanoTime() >= deadlineNs) {
				break;
			}
		}
		// Force invalidation when the burst completes; otherwise rate-limit to 20 Hz so multi-frame
		// throttled drains don't nuke shadow and particle light caches on every 240 FPS frame.
		budget.chargeOptional(System.nanoTime() - startNs);
		ephemera$invalidateLightCaches(startNs, this.lightUpdateQueue.isEmpty());
		ci.cancel();
	}

	@Unique
	private void ephemera$invalidateLightCaches(long nowNs, boolean force) {
		if (force || !ephemera$lightInvalidateInit || (nowNs - ephemera$lastLightInvalidateNs) >= EPHEMERA$LIGHT_INVALIDATE_INTERVAL_NS) {
			ephemera$lastLightInvalidateNs = nowNs;
			ephemera$lightInvalidateInit = true;
			ParticleCullingManager.invalidateLight();
			FastShadowCache.bumpLightEpoch();
		}
	}

	@Inject(method = "tickEntities", at = @At("RETURN"))
	private void ephemera$leashes(CallbackInfo ci) {
		EntityOcclusionManager.trackLeashes((ClientLevel) (Object) this);
	}
}
