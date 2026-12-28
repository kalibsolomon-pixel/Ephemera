package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.blaze3d.buffers.GpuBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Retains warm fence-complete GPU buffers in {@code StagedVertexBuffer$GpuBufferPool.available}
 * across frames instead of destroying every idle buffer at {@code endFrame()}. Uses 10-second
 * wall-clock idle eviction amortized to at most one idle close per frame (while enforcing hard
 * count and byte caps immediately) to avoid periodic GPU buffer destruction spikes.
 *
 * <p>Timestamps are stored in flat parallel arrays sized for the small-buffer reserve
 * instead of a hash map, eliminating per-take {@code System.identityHashCode} and {@code shiftKeys}
 * overhead on every frame.
 */
@Mixin(targets = "net.minecraft.client.renderer.StagedVertexBuffer$GpuBufferPool")
abstract class StagedVertexBufferPoolMixin {
	@Unique private static final int EPHEMERA$MAX_IDLE_BUFFERS = 4;
	@Unique private static final long EPHEMERA$MAX_IDLE_BYTES = 16L * 1024L * 1024L;
	// Shared staging and vertex buffers can retire in groups of eight on OpenGL.
	// Cutting them back to four forces repeated driver allocations on the next burst.
	@Unique private static final int EPHEMERA$SMALL_POOL_COUNT = 8;
	@Unique private static final long EPHEMERA$SMALL_POOL_BYTES = 2L * 1024L * 1024L;
	// Vanilla rounds requests up to 256 KiB and accepts up to four times that rounded size.
	@Unique private static final long EPHEMERA$FITS_SMALLEST_REQUEST = 4L * 256L * 1024L;
	@Unique private static final long EPHEMERA$IDLE_EVICT_NS = 10_000_000_000L;
	@Unique private static final int EPHEMERA$MAX_RECYCLE_LISTS = 4;
	@Unique private static final int EPHEMERA$MAX_RETAINED_LIST_SIZE = 16;

	@Shadow @Final private List<GpuBuffer> available;
	@Shadow @Final private List<StagedVertexBuffer.GpuBufferPool.PendingRecycle> pendingRecycle;

	@Unique private GpuBuffer[] ephemera$idleBufs;
	@Unique private long[] ephemera$idleSince;
	@Unique private int ephemera$idleCount;
	@Unique @SuppressWarnings("unchecked")
	private final ArrayList<GpuBuffer>[] ephemera$recycleListPool = new ArrayList[EPHEMERA$MAX_RECYCLE_LISTS];
	@Unique private int ephemera$recycleListPoolSize;
	@Unique private final long[] ephemera$smallReserveProbe = new long[EPHEMERA$MAX_IDLE_BUFFERS + 1];

	@Unique
	private long ephemera$getIdleSince(GpuBuffer buf) {
		int count = this.ephemera$idleCount;
		GpuBuffer[] bufs = this.ephemera$idleBufs;
		for (int i = 0; i < count; i++) {
			if (bufs[i] == buf) {
				return this.ephemera$idleSince[i];
			}
		}
		return Long.MIN_VALUE;
	}

	@Unique
	private void ephemera$putIdleSince(GpuBuffer buf, long since) {
		GpuBuffer[] bufs = this.ephemera$idleBufs;
		long[] times = this.ephemera$idleSince;
		int count = this.ephemera$idleCount;
		if (bufs == null) {
			bufs = this.ephemera$idleBufs = new GpuBuffer[EPHEMERA$SMALL_POOL_COUNT + 2];
			times = this.ephemera$idleSince = new long[EPHEMERA$SMALL_POOL_COUNT + 2];
		} else if (count == bufs.length) {
			int next = bufs.length * 2;
			bufs = this.ephemera$idleBufs = Arrays.copyOf(bufs, next);
			times = this.ephemera$idleSince = Arrays.copyOf(times, next);
		}
		bufs[count] = buf;
		times[count] = since;
		this.ephemera$idleCount = count + 1;
	}

	@Unique
	private void ephemera$removeIdle(GpuBuffer buf) {
		int count = this.ephemera$idleCount;
		if (count == 0) {
			return;
		}
		GpuBuffer[] bufs = this.ephemera$idleBufs;
		for (int i = 0; i < count; i++) {
			if (bufs[i] == buf) {
				int last = count - 1;
				bufs[i] = bufs[last];
				this.ephemera$idleSince[i] = this.ephemera$idleSince[last];
				bufs[last] = null;
				this.ephemera$idleCount = last;
				return;
			}
		}
	}

	@Unique
	private void ephemera$clearIdle() {
		int count = this.ephemera$idleCount;
		if (count > 0) {
			Arrays.fill(this.ephemera$idleBufs, 0, count, null);
			this.ephemera$idleCount = 0;
		}
	}

	@ModifyReturnValue(method = "takeBestAvailable", at = @At("RETURN"))
	private GpuBuffer ephemera$clearAgeOnTake(GpuBuffer taken) {
		if (taken != null && this.ephemera$idleCount > 0) {
			ephemera$removeIdle(taken);
		}
		return taken;
	}

	@Redirect(
		method = "endFrame",
		at = @At(value = "INVOKE", target = "Ljava/util/List;copyOf(Ljava/util/Collection;)Ljava/util/List;")
	)
	@SuppressWarnings("unchecked")
	private List<GpuBuffer> ephemera$copyUsedIntoPooledList(Collection<GpuBuffer> used) {
		if (!EphemeraCommon.config().backendGlDispatchCache && !EphemeraCommon.config().backendVulkanModernGpu) {
			return List.copyOf(used);
		}
		ArrayList<GpuBuffer> copy;
		int poolSize = this.ephemera$recycleListPoolSize;
		if (poolSize > 0) {
			copy = this.ephemera$recycleListPool[--poolSize];
			this.ephemera$recycleListPool[poolSize] = null;
			this.ephemera$recycleListPoolSize = poolSize;
		} else {
			copy = new ArrayList<>(Math.max(4, used.size()));
		}
		if (used instanceof List<?> list) {
			for (int i = 0, n = list.size(); i < n; i++) {
				copy.add((GpuBuffer) list.get(i));
			}
		} else {
			copy.addAll(used);
		}
		return copy;
	}

	/**
	 * @author Ephemera
	 * @reason Indexed fence-recycle pass eliminating per-frame removeIf Predicate capture and returning pooled lists.
	 */
	@Overwrite
	private void tryRecycleBuffers() {
		List<StagedVertexBuffer.GpuBufferPool.PendingRecycle> pending = this.pendingRecycle;
		int n = pending.size();
		if (n == 0) {
			return;
		}
		List<GpuBuffer> avail = this.available;
		int write = 0;
		for (int i = 0; i < n; i++) {
			StagedVertexBuffer.GpuBufferPool.PendingRecycle entry = pending.get(i);
			List<GpuBuffer> recycled = entry.tryRecycle();
			if (recycled != null) {
				int m = recycled.size();
				for (int j = 0; j < m; j++) {
					avail.add(recycled.get(j));
				}
				if (recycled instanceof ArrayList<GpuBuffer> list && m <= EPHEMERA$MAX_RETAINED_LIST_SIZE
						&& this.ephemera$recycleListPoolSize < EPHEMERA$MAX_RECYCLE_LISTS) {
					list.clear();
					this.ephemera$recycleListPool[this.ephemera$recycleListPoolSize++] = list;
				}
			} else {
				if (write != i) {
					pending.set(write, entry);
				}
				write++;
			}
		}
		for (int i = n - 1; i >= write; i--) {
			pending.remove(i);
		}
	}

	@Redirect(
		method = "endFrame",
		at = @At(value = "INVOKE", target = "Ljava/util/List;isEmpty()Z", ordinal = 1)
	)
	private boolean ephemera$retainWarmIdleBuffers(List<GpuBuffer> avail) {
		if (!EphemeraCommon.config().backendGlDispatchCache && !EphemeraCommon.config().backendVulkanModernGpu) {
			ephemera$clearIdle();
			return avail.isEmpty();
		}
		if (avail.isEmpty()) {
			ephemera$clearIdle();
			return true;
		}
		ephemera$trimIdleBuffers(avail, System.nanoTime());
		// Tell vanilla the remaining available list needs no unconditional close+clear.
		return true;
	}

	@Unique
	void ephemera$trimIdleBuffers(List<GpuBuffer> avail, long now) {
		if (now == Long.MIN_VALUE) {
			now = Long.MIN_VALUE + 1L;
		}
		// 1. Stamp newly recycled buffers, sum live bytes, and identify the single oldest expired buffer.
		long totalBytes = 0L;
		int bestExpiredIdx = -1;
		long bestExpiredAge = -1L;
		for (int i = avail.size() - 1; i >= 0; i--) {
			GpuBuffer buf = avail.get(i);
			long since = ephemera$getIdleSince(buf);
			long size = buf.size();
			if (since == Long.MIN_VALUE) {
				ephemera$putIdleSince(buf, now);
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
			ephemera$removeIdle(expired);
			totalBytes -= expired.size();
			expired.close();
		}
		// 3. Enforce hard caps immediately, starting with the oldest (largest on a tie).
		while (avail.size() > EPHEMERA$SMALL_POOL_COUNT
				|| (avail.size() > EPHEMERA$MAX_IDLE_BUFFERS && totalBytes > EPHEMERA$SMALL_POOL_BYTES)
				|| (totalBytes > EPHEMERA$MAX_IDLE_BYTES && !avail.isEmpty())) {
			int victim = 0;
			GpuBuffer vBuf = avail.get(0);
			long vAge = now - ephemera$getIdleSince(vBuf);
			long vSize = vBuf.size();
			for (int i = 1, n = avail.size(); i < n; i++) {
				GpuBuffer c = avail.get(i);
				long cAge = now - ephemera$getIdleSince(c);
				long cSize = c.size();
				if (cAge > vAge || (cAge == vAge && cSize > vSize)) {
					victim = i;
					vBuf = c;
					vAge = cAge;
					vSize = cSize;
				}
			}
			// At the count cap only, a larger buffer in the first four size classes can
			// handle every request a smaller one can. Keep it for the next burst instead
			// of recreating it — unless dropping it preserves a >4-buffer small reserve
			// within 2 MiB. Never extend its idle deadline or exceed the byte cap.
			if (totalBytes <= EPHEMERA$MAX_IDLE_BYTES && vSize <= EPHEMERA$FITS_SMALLEST_REQUEST
					&& !ephemera$preservesSmallReserve(avail, victim)) {
				for (int i = 0, n = avail.size(); i < n; i++) {
					GpuBuffer candidate = avail.get(i);
					long cSize = candidate.size();
					long cAge = now - ephemera$getIdleSince(candidate);
					if (cSize < vSize || (cSize == vSize && cAge > vAge)) {
						victim = i;
						vBuf = candidate;
						vAge = cAge;
						vSize = cSize;
					}
				}
			}
			avail.remove(victim);
			ephemera$removeIdle(vBuf);
			totalBytes -= vSize;
			vBuf.close();
		}
	}

	@Unique
	private boolean ephemera$preservesSmallReserve(List<GpuBuffer> avail, int excludedVictim) {
		long[] smallest = this.ephemera$smallReserveProbe;
		int need = smallest.length;
		int found = 0;
		int maxIdx = 0;
		long maxVal = -1L;
		for (int i = 0, n = avail.size(); i < n; i++) {
			if (i == excludedVictim) {
				continue;
			}
			long size = avail.get(i).size();
			if (found < need) {
				smallest[found] = size;
				if (size > maxVal) {
					maxVal = size;
					maxIdx = found;
				}
				found++;
			} else if (size < maxVal) {
				smallest[maxIdx] = size;
				maxVal = smallest[0];
				maxIdx = 0;
				for (int j = 1; j < need; j++) {
					if (smallest[j] > maxVal) {
						maxVal = smallest[j];
						maxIdx = j;
					}
				}
			}
		}
		if (found < need) {
			return false;
		}
		long sum = 0L;
		for (int i = 0; i < need; i++) {
			sum += smallest[i];
		}
		return sum <= EPHEMERA$SMALL_POOL_BYTES;
	}

	@Inject(method = "close", at = @At("TAIL"))
	private void ephemera$clearIdleMapOnClose(CallbackInfo ci) {
		ephemera$clearIdle();
		for (int i = 0; i < this.ephemera$recycleListPoolSize; i++) {
			this.ephemera$recycleListPool[i] = null;
		}
		this.ephemera$recycleListPoolSize = 0;
	}
}
