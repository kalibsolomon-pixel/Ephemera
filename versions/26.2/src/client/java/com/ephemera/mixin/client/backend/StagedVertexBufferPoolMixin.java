package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.mojang.blaze3d.buffers.GpuBuffer;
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
 * Retains warm fence-complete GPU buffers in {@code StagedVertexBuffer$GpuBufferPool.available}
 * across frames instead of destroying every idle buffer at {@code endFrame()}. Uses 10-second
 * wall-clock idle eviction amortized to at most one idle close per frame (while enforcing hard
 * count and byte caps immediately) to avoid periodic GPU buffer destruction spikes.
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
	private boolean ephemera$retainWarmIdleBuffers(List<GpuBuffer> avail) {
		if (!EphemeraCommon.config().backendGlDispatchCache && !EphemeraCommon.config().backendVulkanModernGpu) {
			if (this.ephemera$idleSince != null) {
				this.ephemera$idleSince.clear();
			}
			return avail.isEmpty();
		}
		if (avail.isEmpty()) {
			return true;
		}
		long now = System.nanoTime();
		if (now == Long.MIN_VALUE) {
			now = Long.MIN_VALUE + 1L;
		}
		Reference2LongOpenHashMap<GpuBuffer> idleMap = ephemera$idleMap();
		// 1. Stamp newly recycled buffers, sum live bytes, and identify the single oldest expired buffer.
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
		// 2. Amortized idle eviction: close at most 1 age-expired buffer per frame.
		if (bestExpiredIdx >= 0) {
			GpuBuffer expired = avail.remove(bestExpiredIdx);
			idleMap.removeLong(expired);
			totalBytes -= expired.size();
			expired.close();
		}
		// 3. Enforce hard count and byte caps immediately, evicting oldest (largest on tie) first.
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
		// Tell vanilla the remaining available list needs no unconditional close+clear.
		return true;
	}

	@Inject(method = "close", at = @At("TAIL"))
	private void ephemera$clearIdleMapOnClose(CallbackInfo ci) {
		if (this.ephemera$idleSince != null) {
			this.ephemera$idleSince.clear();
		}
	}
}
