package com.ephemera.mixin.client.fastwrite;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Exposes flat particle arrays inside {@code QuadParticleRenderState$Storage} for batched native vertex writes. */
@Mixin(targets = "net.minecraft.client.renderer.state.level.QuadParticleRenderState$Storage")
public interface QuadParticleStorageAccess {
	@Accessor("floatValues")
	float[] ephemera$floatValues();

	@Accessor("intValues")
	int[] ephemera$intValues();

	@Accessor("currentParticleIndex")
	int ephemera$count();
}
