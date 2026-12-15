package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.FrustumFastCube;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.culling.Frustum;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Reuses a single {@link Frustum} instance on {@link Camera#prepareCullFrustum} for normal
 * render-thread frames instead of allocating a new {@code Frustum}, {@code FrustumIntersection},
 * {@code Vector4f[6]}, 7 {@code Vector4f}s, and {@code Matrix4f} every frame (~3.6 MB / 6 s at
 * 240 FPS).
 *
 * <p>Safe against aliasing because:
 * <ul>
 *   <li>Debug capture ({@code captureFrustum == true}) allocates a fresh frozen {@link Frustum}.</li>
 *   <li>{@code Camera.extractRenderState} copies into {@code CameraRenderState.cullFrustum} via
 *       {@code Frustum.set}, where {@link FrustumFastMixin} copies {@code viewVector} by value
 *       rather than sharing the reference.</li>
 *   <li>{@code SectionOcclusionGraph.offsetFrustum} deep-copies via {@code new Frustum(other)}
 *       before handing off to background threads.</li>
 * </ul>
 */
@Mixin(Camera.class)
abstract class CameraCullFrustumReuseMixin {
	@Shadow private boolean captureFrustum;
	@Shadow @Nullable private Frustum capturedFrustum;

	@Unique @Nullable private Frustum ephemera$reusableFrustum;

	@Redirect(
		method = "prepareCullFrustum",
		at = @At(
			value = "NEW",
			target = "(Lorg/joml/Matrix4fc;Lorg/joml/Matrix4f;)Lnet/minecraft/client/renderer/culling/Frustum;"
		)
	)
	private Frustum ephemera$reuseCullFrustum(Matrix4fc modelView, Matrix4f projection) {
		if (this.captureFrustum || !RenderSystem.isOnRenderThread()) {
			return new Frustum(modelView, projection);
		}
		Frustum cached = this.ephemera$reusableFrustum;
		if (cached == null || cached == this.capturedFrustum) {
			cached = new Frustum(modelView, projection);
			this.ephemera$reusableFrustum = cached;
			return cached;
		}
		if (cached instanceof FrustumFastCube fast) {
			fast.ephemera$recalculate(modelView, projection);
			return cached;
		}
		return new Frustum(modelView, projection);
	}
}
