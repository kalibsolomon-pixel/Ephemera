package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.vulkan.ProjectionCapture;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Remembers which matrix each projection buffer holds, for the mesh terrain engine's {@code Mvp}. */
@Mixin(ProjectionMatrixBuffer.class)
abstract class ProjectionMatrixCaptureMixin {
	@Inject(method = "writeBuffer", at = @At("RETURN"))
	private void ephemera$capture(Matrix4f matrix, CallbackInfoReturnable<?> cir) {
		ProjectionCapture.record(cir.getReturnValue(), matrix);
	}
}
