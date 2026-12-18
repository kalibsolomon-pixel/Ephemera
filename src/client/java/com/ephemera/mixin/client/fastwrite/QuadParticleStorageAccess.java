package com.ephemera.mixin.client.fastwrite;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Exposes flat particle arrays inside {@code QuadParticleRenderState$Storage} for batched native vertex writes and direct inline particle emission. */
@Mixin(targets = "net.minecraft.client.renderer.state.level.QuadParticleRenderState$Storage")
public interface QuadParticleStorageAccess {
	@Accessor("capacity")
	int ephemera$capacity();

	@Accessor("floatValues")
	float[] ephemera$floatValues();

	@Accessor("intValues")
	int[] ephemera$intValues();

	@Accessor("currentParticleIndex")
	int ephemera$count();

	@Accessor("currentParticleIndex")
	void ephemera$setCount(int count);

	@Invoker("grow")
	void ephemera$grow();
}
