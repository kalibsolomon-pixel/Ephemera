package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.ArenaUploads;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.vertex.UberGpuBuffer;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** An upload gives its sections new places, so what they remember about the old ones goes. */
@Mixin(UberGpuBuffer.class)
abstract class SectionSliceForgetMixin {
	@Shadow @Final private Object2ObjectOpenHashMap<Object, ?> stagedAllocations;

	@Inject(method = "uploadStagedAllocations", at = @At("HEAD"))
	private void ephemera$forgetPlaces(GpuDevice device, CommandEncoder encoder, CallbackInfoReturnable<Boolean> cir) {
		if (this.stagedAllocations.isEmpty()) return;
		for (Object key : this.stagedAllocations.keySet()) {
			if (key instanceof ArenaUploads.Mesh mesh) mesh.ephemera$forgetSlices();
		}
	}
}
