package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.GlProgramBindings;
import com.mojang.blaze3d.opengl.GlProgram;
import com.mojang.blaze3d.opengl.Uniform;
import java.util.Map;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Keep the binding plan and sampler assignments exactly as long as the linked program. */
@Mixin(GlProgram.class)
abstract class GlProgramSlotsMixin implements GlProgramBindings.Owner {
	@Unique private GlProgramBindings ephemera$plan;

	@Inject(method = "setupBindGroupLayouts", at = @At("RETURN"))
	private void ephemera$invalidatePlan(CallbackInfo ci) {
		ephemera$plan = null;
	}

	@Override
	public GlProgramBindings ephemera$bindings(Map<String, Uniform> uniforms) {
		GlProgramBindings plan = ephemera$plan;
		if (plan == null || plan.uniforms != uniforms || plan.all.size() != uniforms.size()) {
			ephemera$plan = plan = new GlProgramBindings(uniforms);
		}
		return plan;
	}
}
