package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.UberGpuBufferHysteresis;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.TlsfAllocator;
import com.mojang.blaze3d.vertex.UberGpuBuffer;
import java.util.List;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Retains newly emptied {@code UberGpuBufferHeap} allocations across brief flight churn while
 * releasing idle heaps after a bounded cooldown.
 */
@Mixin(UberGpuBuffer.class)
public abstract class UberGpuBufferHeapHysteresisMixin {
	@Shadow @Final private String name;
	@Shadow @Final private List<?> nodes;

	@WrapOperation(
		method = "uploadStagedAllocations",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/TlsfAllocator;isCompletelyFree()Z")
	)
	private boolean ephemera$heapRetentionHysteresis(TlsfAllocator allocator, Operation<Boolean> original) {
		boolean free = original.call(allocator);
		return UberGpuBufferHysteresis.shouldCloseHeap(allocator, free, name, nodes.size());
	}
}
