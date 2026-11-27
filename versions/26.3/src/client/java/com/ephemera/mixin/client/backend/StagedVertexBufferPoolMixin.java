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
 * buffers (capped at 16 MiB and 180 idle frames) across {@code endFrame()} while preserving 26.3's
 * trailing {@code tryRecycleBuffers()} call and full {@code close()} drain.
 */
@Mixin(targets = "net.minecraft.client.renderer.StagedVertexBuffer$GpuBufferPool")
abstract class StagedVertexBufferPoolMixin {
	@Unique private static final int EPHEMERA$MAX_IDLE_BUFFERS = 4;
	@Unique private static final long EPHEMERA$MAX_IDLE_BYTES = 16L * 1024L * 1024L;
	@Unique private static final long EPHEMERA$IDLE_EVICT_FRAMES = 180L;

	@Shadow @Final private List<GpuBuffer> available;

	@Unique private final Reference2LongOpenHashMap<GpuBuffer> ephemera$idleSince = new Reference2LongOpenHashMap<>(8);
	@Unique private long ephemera$frame;

	@Inject(method = "takeBestAvailable", at = @At("RETURN"))
	private void ephemera$clearAgeOnTake(int minSize, int maxSize, CallbackInfoReturnable<GpuBuffer> cir) {
		GpuBuffer taken = cir.getReturnValue();
		if (taken != null) {
			ephemera$idleSince.removeLong(taken);
		}
	}

	@Redirect(
		method = "endFrame",
		at = @At(value = "INVOKE", target = "Ljava/util/List;isEmpty()Z", ordinal = 1)
	)
	private boolean ephemera$skipEagerAvailableDrain(List<GpuBuffer> avail) {
		if (!EphemeraCommon.config().backendGlDispatchCache && !EphemeraCommon.config().backendVulkanModernGpu) {
			ephemera$idleSince.clear();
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
		long frame = ++ephemera$frame;
		if (avail.isEmpty()) {
			return;
		}
		long totalBytes = 0L;
		for (int i = avail.size() - 1; i >= 0; i--) {
			GpuBuffer buf = avail.get(i);
			long since = ephemera$idleSince.getOrDefault(buf, -1L);
			if (since < 0L) {
				ephemera$idleSince.put(buf, frame);
				totalBytes += buf.size();
			} else if (frame - since >= EPHEMERA$IDLE_EVICT_FRAMES) {
				avail.remove(i);
				ephemera$idleSince.removeLong(buf);
				buf.close();
			} else {
				totalBytes += buf.size();
			}
		}
		while (avail.size() > EPHEMERA$MAX_IDLE_BUFFERS || (totalBytes > EPHEMERA$MAX_IDLE_BYTES && !avail.isEmpty())) {
			int victim = 0;
			GpuBuffer vBuf = avail.get(0);
			long vSince = ephemera$idleSince.getOrDefault(vBuf, frame);
			long vSize = vBuf.size();
			for (int i = 1, n = avail.size(); i < n; i++) {
				GpuBuffer c = avail.get(i);
				long cSince = ephemera$idleSince.getOrDefault(c, frame);
				long cSize = c.size();
				if (cSince < vSince || (cSince == vSince && cSize > vSize)) {
					victim = i;
					vBuf = c;
					vSince = cSince;
					vSize = cSize;
				}
			}
			avail.remove(victim);
			ephemera$idleSince.removeLong(vBuf);
			totalBytes -= vSize;
			vBuf.close();
		}
	}

	@Inject(method = "close", at = @At("TAIL"))
	private void ephemera$clearIdleMapOnClose(CallbackInfo ci) {
		ephemera$idleSince.clear();
	}
}
