package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.terrain.CountedUniformStorage;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import net.minecraft.client.renderer.DynamicUniformStorage;
import net.minecraft.client.renderer.DynamicUniforms;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Pre-sizes vanilla {@link DynamicUniformStorage} rings ({@code "Chunk Sections UBO"} and
 * {@code "Dynamic Transforms UBO"}) to eliminate repeated mid-session GPU buffer reallocations and
 * VMA frees during arena transitions, chunk fades, and dense entity bursts.
 */
@Mixin(DynamicUniforms.class)
abstract class DynamicUniformStorageMixin {
	@Shadow @Final private static Vector4fc WHITE;
	@Shadow @Final private static Vector3fc NO_OFFSET;
	@Shadow @Final private static Matrix4fc IDENTITY_TEXTURE_TRANSFORM;
	@Shadow @Final private DynamicUniformStorage<DynamicUniforms.Transform> transforms;

	@Shadow public abstract GpuBufferSlice writeTransform(DynamicUniforms.Transform transform);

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

	/**
	 * @author Ephemera
	 * @reason Routes through value-snapshotting fast path without allocating a {@code Transform} record.
	 */
	@Overwrite
	public GpuBufferSlice writeTransform(Matrix4f modelView) {
		if (this.transforms instanceof CountedUniformStorage fast) {
			return fast.ephemera$writeTransform(modelView, WHITE, NO_OFFSET, IDENTITY_TEXTURE_TRANSFORM);
		}
		return this.writeTransform(new DynamicUniforms.Transform(modelView, WHITE, NO_OFFSET, IDENTITY_TEXTURE_TRANSFORM));
	}

	/**
	 * @author Ephemera
	 * @reason Routes through value-snapshotting fast path without allocating a {@code Transform} record.
	 */
	@Overwrite
	public GpuBufferSlice writeTransform(Matrix4f modelView, Vector4f colorModulator) {
		if (this.transforms instanceof CountedUniformStorage fast) {
			return fast.ephemera$writeTransform(modelView, colorModulator, NO_OFFSET, IDENTITY_TEXTURE_TRANSFORM);
		}
		return this.writeTransform(new DynamicUniforms.Transform(modelView, colorModulator, NO_OFFSET, IDENTITY_TEXTURE_TRANSFORM));
	}

	/**
	 * @author Ephemera
	 * @reason Routes through value-snapshotting fast path without allocating a {@code Transform} record.
	 */
	@Overwrite
	public GpuBufferSlice writeTransform(Matrix4f modelView, Matrix4f textureMatrix) {
		if (this.transforms instanceof CountedUniformStorage fast) {
			return fast.ephemera$writeTransform(modelView, WHITE, NO_OFFSET, textureMatrix);
		}
		return this.writeTransform(new DynamicUniforms.Transform(modelView, WHITE, NO_OFFSET, textureMatrix));
	}

	/**
	 * @author Ephemera
	 * @reason Routes through value-snapshotting fast path without allocating a {@code Transform} record.
	 */
	@Overwrite
	public GpuBufferSlice writeTransform(Matrix4f modelView, Vector4f colorModulator, Vector3f modelOffset, Matrix4f textureMatrix) {
		if (this.transforms instanceof CountedUniformStorage fast) {
			return fast.ephemera$writeTransform(modelView, colorModulator, modelOffset, textureMatrix);
		}
		return this.writeTransform(new DynamicUniforms.Transform(modelView, colorModulator, modelOffset, textureMatrix));
	}
}
