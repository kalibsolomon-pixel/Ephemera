package com.ephemera.mixin.client.terrain;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.terrain.IvyBridgeTerrain;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.RenderBuffers;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(RenderBuffers.class)
abstract class IvyBridgeBuffersMixin {
	// The device is ready here, before any section workers start.
	@ModifyArg(method = "<init>", index = 0, at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/SectionBufferBuilderPool;allocate(I)Lnet/minecraft/client/renderer/SectionBufferBuilderPool;"))
	private int ephemera$builderPacks(int requested) {
		var device = RenderSystem.getDevice();
		return IvyBridgeTerrain.configure(device.getRenderer(), device.getVendor(), requested,
			Runtime.getRuntime().availableProcessors(), EphemeraCommon.config());
	}
}
