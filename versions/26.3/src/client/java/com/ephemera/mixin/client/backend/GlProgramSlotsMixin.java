package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.GlProgramSlots;
import com.mojang.renderpearl.backend.opengl.GlProgram;
import com.mojang.renderpearl.backend.opengl.Uniform;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GlProgram.class)
abstract class GlProgramSlotsMixin implements GlProgramSlots {
	@Shadow public abstract Uniform getUniform(int binding);
	@Unique private Uniform[] ephemera$slots;

	// RenderPearl links sampler units and compiles state constants at pipeline creation.
	// Snapshot its immutable slots once per link. Sparse high bindings retain the native lookup.
	@Inject(method = "setupBindGroupLayouts", at = @At("RETURN"))
	private void ephemera$snapshotBindings(CallbackInfo ci) {
		Uniform[] slots = new Uniform[32];
		for (int i = 0; i < slots.length; i++) slots[i] = getUniform(i);
		ephemera$slots = slots;
	}

	@Override public Uniform[] ephemera$bindingSlots() { return ephemera$slots; }
}
