package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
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
 * warm blocks in {@code freeBlocks} across submits with idle eviction, preserving 26.3's
 * {@code suboptimal()} retirement frees and full drain on {@code close()}.
 */
@Mixin(TransientBlockAllocator.class)
abstract class TransientBlockAllocatorMixin<T extends TransientBlockAllocator.Allocator.Block> {
	@Unique private static final int EPHEMERA$MAX_WARM_BLOCKS = 2;
	@Unique private static final int EPHEMERA$IDLE_EVICT_ROTATES = 180;

	@Shadow @Final private TransientBlockAllocator.Allocator<T> allocator;
	@Shadow @Final private ReferenceArrayList<T> freeBlocks;

	@Unique private boolean ephemera$closed;
	@Unique private int ephemera$idleRotates;

	@Inject(method = "close", at = @At("HEAD"))
	private void ephemera$markClosed(CallbackInfo ci) {
		ephemera$closed = true;
	}

	@Inject(method = "close", at = @At("TAIL"))
	private void ephemera$drainRetainedOnClose(CallbackInfo ci) {
		ephemera$freeAll();
	}

	@Inject(method = "allocateBlock", at = @At("HEAD"))
	private void ephemera$noteReuse(CallbackInfoReturnable<T> cir) {
		if (!freeBlocks.isEmpty()) {
			ephemera$idleRotates = 0;
		}
	}

	@Redirect(
		method = "rotate",
		at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/objects/ReferenceArrayList;forEach(Ljava/util/function/Consumer;)V")
	)
	private void ephemera$retainWarmBlocksOnRotate(ReferenceArrayList<T> list, Consumer<? super T> action) {
		if (ephemera$closed || !(EphemeraCommon.config().backendVulkanModernGpu || EphemeraCommon.config().terrainVulkanMeshShaders)) {
			list.forEach(action);
			return;
		}
		if (list.isEmpty()) {
			return;
		}
		if (++ephemera$idleRotates >= EPHEMERA$IDLE_EVICT_ROTATES) {
			ephemera$idleRotates = 0;
			list.forEach(action);
			list.clear();
			return;
		}
		ephemera$trimToWarmCap();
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
