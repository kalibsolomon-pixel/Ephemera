package com.ephemera.mixin.client.visuals;

import com.ephemera.visuals.AnisotropyService;
import com.ephemera.visuals.HeldWorldLightTracker;
import com.ephemera.visuals.VisualsRuntime;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.buffers.Std140Builder;
import java.nio.ByteBuffer;
import net.minecraft.client.renderer.GlobalSettingsUniform;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * 26.3 counterpart of {@code GlobalSettingsUniformMixin}: appends {@code EphemeraHeldLightPos} and
 * {@code EphemeraHeldLightParam} at the tail of {@code Globals} (std140-aligned) so RenderPearl
 * OpenGL and Vulkan {@code core/terrain} shaders can read Ephemera's optional held-item world light
 * with zero extra descriptor bindings.
 *
 * <p>Stands down automatically for Sodium, VulkanMod, Canvas, Nvidium, and dynamic-lighting mods.
 */
@Mixin(GlobalSettingsUniform.class)
public abstract class GlobalSettingsUniformMixin {
	@ModifyArg(
		method = "<init>",
		at = @At(
			value = "INVOKE",
			target = "Lcom/mojang/renderpearl/api/device/GpuDevice;createBuffer(Ljava/util/function/Supplier;IJ)Lcom/mojang/renderpearl/api/buffers/GpuBuffer;"
		),
		index = 2
	)
	private long ephemera$expandGlobalsBuffer(long vanillaSize) {
		return ((vanillaSize + 15L) & ~15L) + 32L;
	}

	@ModifyArg(
		method = "update",
		at = @At(
			value = "INVOKE",
			target = "Lcom/mojang/blaze3d/buffers/Std140Builder;onStack(Lorg/lwjgl/system/MemoryStack;I)Lcom/mojang/blaze3d/buffers/Std140Builder;"
		),
		index = 1
	)
	private int ephemera$expandGlobalsBuilder(int vanillaSize) {
		return ((vanillaSize + 15) & ~15) + 32;
	}

	/** Tells the terrain shader when its sampler has no anisotropy. */
	@ModifyArg(
		method = "update",
		at = @At(
			value = "INVOKE",
			target = "Lcom/mojang/blaze3d/buffers/Std140Builder;putInt(I)Lcom/mojang/blaze3d/buffers/Std140Builder;",
			ordinal = 1
		)
	)
	private int ephemera$plainFiltering(int useRgss) {
		return AnisotropyService.filterMode(useRgss);
	}

	@WrapOperation(
		method = "update",
		at = @At(
			value = "INVOKE",
			target = "Lcom/mojang/blaze3d/buffers/Std140Builder;get()Ljava/nio/ByteBuffer;"
		)
	)
	private ByteBuffer ephemera$appendHeldWorldLight(
		Std140Builder builder,
		Operation<ByteBuffer> original,
		@Local(argsOnly = true) float partialTick,
		@Local(argsOnly = true) Vec3 cameraPos
	) {
		if (!VisualsRuntime.heldWorldLight()) {
			HeldWorldLightTracker.clear();
			builder.putVec4(0.0f, 0.0f, 0.0f, 0.0f);
			builder.putVec4(0.0f, 0.0f, 0.0f, 0.0f);
			return original.call(builder);
		}
		HeldWorldLightTracker.syncForUniform(cameraPos, partialTick);
		builder.putVec4(
			HeldWorldLightTracker.relX(),
			HeldWorldLightTracker.relY(),
			HeldWorldLightTracker.relZ(),
			HeldWorldLightTracker.invRadius()
		);
		builder.putVec4(HeldWorldLightTracker.blockLight240(), 0.0f, 0.0f, 0.0f);
		return original.call(builder);
	}
}
