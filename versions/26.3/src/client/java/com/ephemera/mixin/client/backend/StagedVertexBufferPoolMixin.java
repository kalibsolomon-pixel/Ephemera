package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import java.util.List;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 26.3 warm idle retention for {@code StagedVertexBuffer$GpuBufferPool}: retains up to 4 warm
 * buffers (capped at 16 MiB and 10 s wall-clock idle, amortized to at most 1 idle close per frame)
 * across {@code endFrame()} while preserving 26.3's trailing {@code tryRecycleBuffers()} call and
 * full {@code close()} drain.
 */
@Mixin(targets = "net.minecraft.client.renderer.StagedVertexBuffer$GpuBufferPool")
abstract class StagedVertexBufferPoolMixin {
	@Unique private static final int EPHEMERA$MAX_IDLE_BUFFERS = 4;
	@Unique private static final long EPHEMERA$MAX_IDLE_BYTES = 16L * 1024L * 1024L;
	@Unique private static final long EPHEMERA$IDLE_EVICT_NS = 10_000_000_000L;

	@Shadow @Final private List<GpuBuffer> available;

	@Unique private Reference2LongOpenHashMap<GpuBuffer> ephemera$idleSince;

	@Unique
	private Reference2LongOpenHashMap<GpuBuffer> ephemera$idleMap() {
		Reference2LongOpenHashMap<GpuBuffer> map = this.ephemera$idleSince;
		if (map == null) {
			map = new Reference2LongOpenHashMap<>(8);
			map.defaultReturnValue(Long.MIN_VALUE);
			this.ephemera$idleSince = map;
		}
		return map;
	}

	@Inject(method = "takeBestAvailable", at = @At("RETURN"))
	private void ephemera$clearAgeOnTake(int minSize, int maxSize, CallbackInfoReturnable<GpuBuffer> cir) {
		GpuBuffer taken = cir.getReturnValue();
		if (taken != null && this.ephemera$idleSince != null) {
			this.ephemera$idleSince.removeLong(taken);
		}
	}

	@Redirect(
		method = "endFrame",
		at = @At(value = "INVOKE", target = "Ljava/util/List;isEmpty()Z", ordinal = 1)
	)
	private boolean ephemera$skipEagerAvailableDrain(List<GpuBuffer> avail) {
		if (!EphemeraCommon.config().backendGlDispatchCache && !EphemeraCommon.config().backendVulkanModernGpu) {
			if (this.ephemera$idleSince != null) {
				this.ephemera$idleSince.clear();
			}
			return avail.isEmpty();
		}
		// Skip vanilla's eager clear of available; ephemera$trimAvailableAfterRecycle enforces the
		// idle budget at endFrame TAIL after vanilla's trailing tryRecycleBuffers() call.
		return true;
	}

	@Inject(method = "endFrame", at = @At("TAIL"))
	private void ephemera$trimAvailableAfterRecycle(CallbackInfo ci) {
		if (!EphemeraCommon.config().backendGlDispatchCache && !EphemeraCommon.config().backendVulkanModernGpu) {
			return;
		}
		List<GpuBuffer> avail = this.available;
		if (avail.isEmpty()) {
			return;
		}
		long now = System.nanoTime();
		if (now == Long.MIN_VALUE) {
			now = Long.MIN_VALUE + 1L;
		}
		Reference2LongOpenHashMap<GpuBuffer> idleMap = ephemera$idleMap();
		long totalBytes = 0L;
		int bestExpiredIdx = -1;
		long bestExpiredAge = -1L;
		for (int i = avail.size() - 1; i >= 0; i--) {
			GpuBuffer buf = avail.get(i);
			long since = idleMap.getLong(buf);
			long size = buf.size();
			if (since == Long.MIN_VALUE) {
				idleMap.put(buf, now);
			} else {
				long age = now - since;
				if (age >= EPHEMERA$IDLE_EVICT_NS && age > bestExpiredAge) {
					bestExpiredAge = age;
					bestExpiredIdx = i;
				}
			}
			totalBytes += size;
		}
		if (bestExpiredIdx >= 0) {
			GpuBuffer expired = avail.remove(bestExpiredIdx);
			idleMap.removeLong(expired);
			totalBytes -= expired.size();
			expired.close();
		}
		while (avail.size() > EPHEMERA$MAX_IDLE_BUFFERS || (totalBytes > EPHEMERA$MAX_IDLE_BYTES && !avail.isEmpty())) {
			int victim = 0;
			GpuBuffer vBuf = avail.get(0);
			long vAge = now - idleMap.getLong(vBuf);
			long vSize = vBuf.size();
			for (int i = 1, n = avail.size(); i < n; i++) {
				GpuBuffer c = avail.get(i);
				long cAge = now - idleMap.getLong(c);
				long cSize = c.size();
				if (cAge > vAge || (cAge == vAge && cSize > vSize)) {
					victim = i;
					vBuf = c;
					vAge = cAge;
					vSize = cSize;
				}
			}
			avail.remove(victim);
			idleMap.removeLong(vBuf);
			totalBytes -= vSize;
			vBuf.close();
		}
	}

	@Inject(method = "close", at = @At("TAIL"))
	private void ephemera$clearIdleMapOnClose(CallbackInfo ci) {
		if (this.ephemera$idleSince != null) {
			this.ephemera$idleSince.clear();
		}
	}
}
