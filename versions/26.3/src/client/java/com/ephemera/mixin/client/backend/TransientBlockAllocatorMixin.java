package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.backend.TransientEvictionPacer;
import com.ephemera.render.backend.TransientRetireSupport;
import com.mojang.renderpearl.backend.util.TransientBlockAllocator;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 26.3 warm block retention and zero-alloc rotation for {@link TransientBlockAllocator}: retains up
 * to 2 non-suboptimal warm blocks in {@code freeBlocks} across submits with 10-second wall-clock
 * idle eviction, preserves 26.3's {@code suboptimal()} retirement frees and full drain on
 * {@code close()}, and pools retirement tasks + lists instead of cloning two
 * {@code ReferenceArrayList}s per frame.
 */
@Mixin(TransientBlockAllocator.class)
abstract class TransientBlockAllocatorMixin<T extends TransientBlockAllocator.Allocator.Block> {
	@Unique private static final int EPHEMERA$MAX_WARM_BLOCKS = 2;
	@Unique private static final long EPHEMERA$IDLE_EVICT_NS = 10_000_000_000L;

	@Shadow @Final private long blockSize;
	@Shadow @Final private TransientBlockAllocator.Allocator<T> allocator;
	@Shadow @Final private ReferenceArrayList<T> freeBlocks;
	@Shadow @Final private ReferenceArrayList<T> usedBlocks;
	@Shadow @Final private ReferenceArrayList<T> specialBlocks;
	@Shadow private T currentBlock;
	@Shadow private long currentOffset;

	@Unique private boolean ephemera$closed;
	@Unique private boolean ephemera$hasIdleSince;
	@Unique private long ephemera$idleSinceNs;
	@Unique private TransientRetireSupport.RetireTask<T>[] ephemera$retirePool;
	@Unique private int[] ephemera$retirePoolCount;
	@Unique private TransientRetireSupport.RetireHandler<T> ephemera$retireHandler;

	@Inject(method = "close", at = @At("HEAD"))
	private void ephemera$markClosed(CallbackInfo ci) {
		ephemera$closed = true;
		ephemera$hasIdleSince = false;
	}

	@Inject(method = "close", at = @At("TAIL"))
	private void ephemera$drainRetainedOnClose(CallbackInfo ci) {
		ephemera$freeAll();
	}

	@Inject(method = "allocateBlock", at = @At("HEAD"))
	private void ephemera$noteReuse(CallbackInfoReturnable<T> cir) {
		ephemera$hasIdleSince = false;
	}

	/**
	 * @author Ephemera
	 * @reason Preserves warm-block retention + 26.3 {@code suboptimal()} retirement while replacing
	 *         per-frame {@code ReferenceArrayList.clone()} (x2) and closure allocations with a
	 *         bounded per-allocator retirement task pool.
	 */
	@Overwrite
	@SuppressWarnings("unchecked")
	public Runnable rotate() {
		this.currentBlock = null;
		this.currentOffset = this.blockSize;
		boolean retainEnabled = !ephemera$closed
			&& (EphemeraCommon.config().backendVulkanModernGpu
				|| EphemeraCommon.config().terrainVulkanMeshShaders
				|| EphemeraCommon.config().backendGlDispatchCache);
		if (!retainEnabled) {
			ephemera$hasIdleSince = false;
			for (int i = 0, n = this.freeBlocks.size(); i < n; i++) {
				this.allocator.free(this.freeBlocks.get(i));
			}
			this.freeBlocks.clear();
		} else if (this.freeBlocks.isEmpty()) {
			ephemera$hasIdleSince = false;
		} else {
			ephemera$trimToWarmCap();
			if (this.freeBlocks.isEmpty()) {
				ephemera$hasIdleSince = false;
			} else {
				long now = System.nanoTime();
				if (!ephemera$hasIdleSince) {
					ephemera$hasIdleSince = true;
					ephemera$idleSinceNs = now;
				} else if (now - ephemera$idleSinceNs >= EPHEMERA$IDLE_EVICT_NS
						&& TransientEvictionPacer.tryClaimFrameEviction()) {
					this.allocator.free(this.freeBlocks.pop());
					if (this.freeBlocks.isEmpty()) {
						ephemera$hasIdleSince = false;
					}
				}
			}
		}

		if (this.usedBlocks.isEmpty() && this.specialBlocks.isEmpty()) {
			return TransientRetireSupport.NOOP;
		}
		if (this.ephemera$retirePool == null) {
			this.ephemera$retirePool = new TransientRetireSupport.RetireTask[TransientRetireSupport.MAX_POOLED_TASKS];
			this.ephemera$retirePoolCount = new int[1];
			this.ephemera$retireHandler = this::ephemera$retireBlocks;
		}
		TransientRetireSupport.RetireTask<T> task;
		synchronized (this.ephemera$retirePool) {
			int c = this.ephemera$retirePoolCount[0];
			if (c > 0) {
				this.ephemera$retirePoolCount[0] = c - 1;
				task = this.ephemera$retirePool[c - 1];
				this.ephemera$retirePool[c - 1] = null;
			} else {
				task = new TransientRetireSupport.RetireTask<>(
					this.ephemera$retireHandler, this.ephemera$retirePool, this.ephemera$retirePoolCount);
			}
		}
		task.armFrom(this.usedBlocks, this.specialBlocks);
		return task;
	}

	@Unique
	private void ephemera$retireBlocks(ReferenceArrayList<T> used, ReferenceArrayList<T> special) {
		int usedCount = used.size();
		if (usedCount > 0) {
			this.freeBlocks.ensureCapacity(this.freeBlocks.size() + usedCount);
			for (int i = 0; i < usedCount; i++) {
				T block = used.get(i);
				if (block.suboptimal()) {
					this.allocator.free(block);
				} else {
					this.freeBlocks.add(block);
				}
			}
		}
		for (int i = 0, n = special.size(); i < n; i++) {
			this.allocator.free(special.get(i));
		}
		if (ephemera$closed) {
			ephemera$freeAll();
		} else if (EphemeraCommon.config().backendVulkanModernGpu
				|| EphemeraCommon.config().terrainVulkanMeshShaders
				|| EphemeraCommon.config().backendGlDispatchCache) {
			ephemera$trimToWarmCap();
		}
	}

	@Unique
	private void ephemera$trimToWarmCap() {
		while (freeBlocks.size() > EPHEMERA$MAX_WARM_BLOCKS) {
			allocator.free(freeBlocks.pop());
		}
	}

	@Unique
	private void ephemera$freeAll() {
		while (!freeBlocks.isEmpty()) {
			allocator.free(freeBlocks.pop());
		}
	}
}
