package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.backend.TransientEvictionPacer;
import com.mojang.renderpearl.backend.util.TransientBlockAllocator;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import java.util.function.Consumer;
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
 * 26.3 warm block retention for {@link TransientBlockAllocator}: retains up to 2 non-suboptimal
 * warm blocks in {@code freeBlocks} across submits with 10-second wall-clock idle eviction globally
 * amortized to at most one idle block per rendered frame, preserving 26.3's {@code suboptimal()}
 * retirement frees and full drain on {@code close()}.
 */
@Mixin(TransientBlockAllocator.class)
abstract class TransientBlockAllocatorMixin<T extends TransientBlockAllocator.Allocator.Block> {
	@Unique private static final int EPHEMERA$MAX_WARM_BLOCKS = 2;
	@Unique private static final long EPHEMERA$IDLE_EVICT_NS = 10_000_000_000L;

	@Shadow @Final private TransientBlockAllocator.Allocator<T> allocator;
	@Shadow @Final private ReferenceArrayList<T> freeBlocks;

	@Unique private boolean ephemera$closed;
	@Unique private boolean ephemera$hasIdleSince;
	@Unique private long ephemera$idleSinceNs;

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

	@Redirect(
		method = "rotate",
		at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/objects/ReferenceArrayList;forEach(Ljava/util/function/Consumer;)V")
	)
	private void ephemera$retainWarmBlocksOnRotate(ReferenceArrayList<T> list, Consumer<? super T> action) {
		if (ephemera$closed || !(EphemeraCommon.config().backendVulkanModernGpu || EphemeraCommon.config().terrainVulkanMeshShaders)) {
			ephemera$hasIdleSince = false;
			list.forEach(action);
			return;
		}
		if (list.isEmpty()) {
			ephemera$hasIdleSince = false;
			return;
		}
		ephemera$trimToWarmCap();
		if (list.isEmpty()) {
			ephemera$hasIdleSince = false;
			return;
		}
		long now = System.nanoTime();
		if (!ephemera$hasIdleSince) {
			ephemera$hasIdleSince = true;
			ephemera$idleSinceNs = now;
			return;
		}
		if (now - ephemera$idleSinceNs >= EPHEMERA$IDLE_EVICT_NS
				&& TransientEvictionPacer.tryClaimFrameEviction()) {
			allocator.free(list.pop());
			if (list.isEmpty()) {
				ephemera$hasIdleSince = false;
			}
		}
	}

	@Redirect(
		method = "rotate",
		at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/objects/ReferenceArrayList;clear()V", ordinal = 0)
	)
	private void ephemera$keepWarmBlocksList(ReferenceArrayList<T> list) {
		if (ephemera$closed || !(EphemeraCommon.config().backendVulkanModernGpu || EphemeraCommon.config().terrainVulkanMeshShaders)) {
			list.clear();
		}
	}

	@Inject(method = "lambda$rotate$1", at = @At("TAIL"))
	private void ephemera$trimAfterRetirement(ReferenceArrayList<T> used, ReferenceArrayList<T> special, CallbackInfo ci) {
		if (ephemera$closed) {
			ephemera$freeAll();
		} else if (EphemeraCommon.config().backendVulkanModernGpu || EphemeraCommon.config().terrainVulkanMeshShaders) {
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
