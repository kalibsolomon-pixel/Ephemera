package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.UberGpuBufferHysteresis;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.TlsfAllocator;
import com.mojang.blaze3d.vertex.UberGpuBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Retains newly emptied {@code UberGpuBufferHeap} allocations across brief flight churn while
 * releasing genuinely idle heaps after {@link UberGpuBufferHysteresis#HEAP_RETENTION_NS}.
 */
@Mixin(UberGpuBuffer.class)
public abstract class UberGpuBufferHeapHysteresisMixin {
	@WrapOperation(
		method = "uploadStagedAllocations",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/TlsfAllocator;isCompletelyFree()Z")
	)
	private boolean ephemera$heapRetentionHysteresis(TlsfAllocator allocator, Operation<Boolean> original) {
		return UberGpuBufferHysteresis.shouldCloseHeap(allocator, original.call(allocator));
	}
}
