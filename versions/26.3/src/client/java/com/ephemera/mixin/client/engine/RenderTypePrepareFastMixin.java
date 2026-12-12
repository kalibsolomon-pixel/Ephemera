package com.ephemera.mixin.client.engine;

import com.ephemera.render.backend.DynamicGpuDataFastMarker;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Eliminates the per-call {@code RenderSystem.getModelViewMatrixCopy()} ({@code new Matrix4f})
 * allocation inside MC 26.3's {@link RenderType#prepare()} (~18–43 MB / 8s) by reusing a single
 * render-thread scratch {@link Matrix4f}. Only active when {@link DynamicGpuDataFastMarker} is
 * installed so {@code DynamicGpuData.writeTransform} snapshots matrix values by copy rather than
 * retaining a reference to the scratch matrix in {@code lastData}.
 */
@Mixin(RenderType.class)
abstract class RenderTypePrepareFastMixin {
	@Unique
	private static final Matrix4f EPHEMERA$SCRATCH_MODEL_VIEW = new Matrix4f();

	@Redirect(
		method = "prepare",
		at = @At(
			value = "INVOKE",
			target = "Lcom/mojang/blaze3d/systems/RenderSystem;getModelViewMatrixCopy()Lorg/joml/Matrix4f;"
		)
	)
	private Matrix4f ephemera$reuseModelViewScratch() {
		if (RenderSystem.isOnRenderThread()
				&& RenderSystem.getDynamicUniforms() instanceof DynamicGpuDataFastMarker marker
				&& marker.ephemera$snapshotsByValue()) {
			return EPHEMERA$SCRATCH_MODEL_VIEW.set(RenderSystem.getModelViewStack());
		}
		return RenderSystem.getModelViewMatrixCopy();
	}
}
