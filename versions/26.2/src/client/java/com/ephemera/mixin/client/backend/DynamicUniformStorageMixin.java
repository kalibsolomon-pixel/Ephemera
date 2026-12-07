package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.renderer.DynamicUniformStorage;
import net.minecraft.client.renderer.DynamicUniforms;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Pre-sizes vanilla {@link DynamicUniformStorage} rings ({@code "Chunk Sections UBO"} and
 * {@code "Dynamic Transforms UBO"}) to eliminate repeated mid-session GPU buffer reallocations and
 * VMA frees during arena transitions, chunk fades, and dense entity bursts.
 */
@Mixin(DynamicUniforms.class)
abstract class DynamicUniformStorageMixin {
	@WrapOperation(
		method = "<init>",
		at = @At(value = "NEW", target = "(Ljava/lang/String;II)Lnet/minecraft/client/renderer/DynamicUniformStorage;")
	)
	private DynamicUniformStorage<?> ephemera$presizeDynamicUniforms(String label, int blockSize, int initialCapacity,
																	 Operation<DynamicUniformStorage<?>> original) {
		int cap = initialCapacity;
		if (EphemeraCommon.config().backendVulkanDispatchCache || EphemeraCommon.config().backendGlDispatchCache) {
			if ("Chunk Sections UBO".equals(label)) {
				cap = Math.max(cap, 256);
			} else if ("Dynamic Transforms UBO".equals(label)) {
				cap = Math.max(cap, 128);
			}
		}
		return original.call(label, blockSize, cap);
	}
}
