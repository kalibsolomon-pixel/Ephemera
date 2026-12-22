package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.SectionFrame;
import com.mojang.blaze3d.textures.GpuSampler;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ChunkSectionsToRender.class)
abstract class ArenaDrawMixin {
	@Inject(method = "renderGroup", at = @At("HEAD"), cancellable = true)
	private void ephemera$drawArenas(ChunkSectionLayerGroup group, GpuSampler sampler, CallbackInfo ci) {
		if (group == ChunkSectionLayerGroup.OPAQUE && SectionFrame.drawOpaque((ChunkSectionsToRender) (Object) this, sampler)) ci.cancel();
	}
}
