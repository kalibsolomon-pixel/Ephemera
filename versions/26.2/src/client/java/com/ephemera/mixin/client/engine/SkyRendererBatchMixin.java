package com.ephemera.mixin.client.engine;

import com.ephemera.EphemeraCommon;
import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.visuals.VisualsRuntime;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTextureView;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Supplier;
import net.minecraft.client.renderer.DynamicUniforms;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import net.minecraft.world.level.dimension.DimensionType;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Merges the Overworld sky draws (top disc, sunrise/sunset fan, sun, moon, stars, and dark disc)
 * into a single {@link RenderPass} with pre-uploaded dynamic transforms and zero per-frame matrix
 * or {@code PoseStack} allocations.
 *
 * <p>Eliminates 2-4 redundant render-pass open/close cycles, FBO rebinds, and state invalidations
 * per frame on both OpenGL and Vulkan while preserving exact vanilla draw order, pipelines, and
 * matrix math. Stands down for the End sky, external shader packs, or when another mod mixes into
 * {@link SkyRenderer}.
 */
@Mixin(LevelRenderer.class)
abstract class SkyRendererBatchMixin {
	@Shadow private SkyRenderer skyRenderer;

	@Unique private static final Supplier<String> EPHEMERA$SKY_LABEL = () -> "Sky";
	@Unique private static final float EPHEMERA$HALF_PI = (float) (Math.PI * 0.5);
	@Unique private static final float EPHEMERA$PI = (float) Math.PI;
	@Unique private static final float EPHEMERA$NEG_HALF_PI = -EPHEMERA$HALF_PI;
	@Unique private static final Vector4f EPHEMERA$BLACK_COLOR = new Vector4f(0.0f, 0.0f, 0.0f, 1.0f);

	@Unique private static int ephemera$skyRendererClean = -1;
	// Distinct reusable scratch objects per draw so vanilla DynamicUniformStorage.lastUniform
	// reference retention stays safe even when CountedUniformStorageMixin is disabled.
	@Unique private final Matrix4f ephemera$topMat = new Matrix4f();
	@Unique private final Matrix4f ephemera$sunriseMat = new Matrix4f();
	@Unique private final Matrix4f ephemera$sunMat = new Matrix4f();
	@Unique private final Matrix4f ephemera$moonMat = new Matrix4f();
	@Unique private final Matrix4f ephemera$starsMat = new Matrix4f();
	@Unique private final Matrix4f ephemera$darkMat = new Matrix4f();
	@Unique private final Vector4f ephemera$topColor = new Vector4f();
	@Unique private final Vector4f ephemera$sunriseColor = new Vector4f();
	@Unique private final Vector4f ephemera$celestialColor = new Vector4f();
	@Unique private final Vector4f ephemera$starsColor = new Vector4f();

	@Unique
	private static boolean ephemera$canBatchSky() {
		int clean = ephemera$skyRendererClean;
		if (clean < 0) {
			clean = ClientMixinIntrospection.hasForeignMixins(SkyRenderer.class) ? 0 : 1;
			ephemera$skyRendererClean = clean;
		}
		return clean == 1
			&& (EphemeraCommon.config().backendGlDispatchCache || EphemeraCommon.config().backendVulkanDispatchCache)
			&& !VisualsRuntime.externalShadersActive();
	}

	@Unique
	private static Vector4f ephemera$fillArgb(Vector4f dst, int argb) {
		return dst.set(
			((argb >>> 16) & 0xFF) * (1.0f / 255.0f),
			((argb >>> 8) & 0xFF) * (1.0f / 255.0f),
			(argb & 0xFF) * (1.0f / 255.0f),
			((argb >>> 24) & 0xFF) * (1.0f / 255.0f)
		);
	}

	@Inject(method = "lambda$addSkyPass$0", at = @At("HEAD"), cancellable = true)
	private void ephemera$batchOverworldSkyPass(GpuBufferSlice fog, SkyRenderState state, CallbackInfo ci) {
		if (state.skybox == DimensionType.Skybox.END
			|| this.skyRenderer == null
			|| !(this.skyRenderer instanceof SkyRendererAccessor sky)
			|| !ephemera$canBatchSky()) {
			return;
		}

		RenderSystem.setShaderFog(fog);

		RenderTarget rt = sky.ephemera$renderTarget();
		GpuTextureView colorView = rt.getColorTextureView();
		GpuTextureView depthView = rt.getDepthTextureView();
		if (colorView == null) {
			return;
		}

		DynamicUniforms dyn = RenderSystem.getDynamicUniforms();
		Matrix4fStack mv = RenderSystem.getModelViewStack();

		// 1. Top sky disc transform
		this.ephemera$topMat.set(mv);
		GpuBufferSlice topDiscUbo = dyn.writeTransform(this.ephemera$topMat, ephemera$fillArgb(this.ephemera$topColor, state.skyColor));

		// 2. Sunrise/sunset transform (only when visible)
		float sunriseAlpha = ARGB.alphaFloat(state.sunriseAndSunsetColor);
		GpuBufferSlice sunriseUbo = null;
		if (sunriseAlpha > 0.001f) {
			float zDeg = Mth.sin(state.sunAngle) < 0.0f ? (EPHEMERA$PI + EPHEMERA$HALF_PI) : EPHEMERA$HALF_PI;
			this.ephemera$sunriseMat.set(mv).rotateX(EPHEMERA$HALF_PI).rotateZ(zDeg).scale(1.0f, 1.0f, sunriseAlpha);
			sunriseUbo = dyn.writeTransform(this.ephemera$sunriseMat, ephemera$fillArgb(this.ephemera$sunriseColor, state.sunriseAndSunsetColor));
		}

		// 3. Sun transform
		float rain = state.rainBrightness;
		this.ephemera$celestialColor.set(1.0f, 1.0f, 1.0f, rain);
		this.ephemera$sunMat.set(mv).rotateY(EPHEMERA$NEG_HALF_PI).rotateX(state.sunAngle).translate(0.0f, 100.0f, 0.0f).scale(30.0f, 1.0f, 30.0f);
		GpuBufferSlice sunUbo = dyn.writeTransform(this.ephemera$sunMat, this.ephemera$celestialColor);

		// 4. Moon transform
		this.ephemera$moonMat.set(mv).rotateY(EPHEMERA$NEG_HALF_PI).rotateX(state.moonAngle).translate(0.0f, 100.0f, 0.0f).scale(20.0f, 1.0f, 20.0f);
		GpuBufferSlice moonUbo = dyn.writeTransform(this.ephemera$moonMat, this.ephemera$celestialColor);

		// 5. Stars transform (only when visible)
		boolean drawStars = state.starBrightness > 0.0f;
		GpuBufferSlice starsUbo = null;
		int starIndexCount = 0;
		if (drawStars) {
			starIndexCount = sky.ephemera$starIndexCount();
			float sb = state.starBrightness;
			this.ephemera$starsColor.set(sb, sb, sb, sb);
			this.ephemera$starsMat.set(mv).rotateY(EPHEMERA$NEG_HALF_PI).rotateX(state.starAngle);
			starsUbo = dyn.writeTransform(this.ephemera$starsMat, this.ephemera$starsColor);
		}

		// 6. Dark disc transform (only when below horizon)
		GpuBufferSlice darkDiscUbo = null;
		if (state.shouldRenderDarkDisc) {
			this.ephemera$darkMat.set(mv).translate(0.0f, 12.0f, 0.0f);
			darkDiscUbo = dyn.writeTransform(this.ephemera$darkMat, EPHEMERA$BLACK_COLOR);
		}

		// Ensure the shared sequential quad index buffer is sized BEFORE opening the RenderPass.
		RenderSystem.AutoStorageIndexBuffer quadIndices = sky.ephemera$quadIndices();
		GpuBuffer indexBuf = quadIndices.getBuffer(drawStars ? Math.max(6, starIndexCount) : 6);
		var indexType = quadIndices.type();
		TextureAtlas celestials = sky.ephemera$celestialsAtlas();

		try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
			EPHEMERA$SKY_LABEL, colorView, Optional.empty(), depthView, OptionalDouble.empty()
		)) {
			// Top sky disc
			pass.setPipeline(RenderPipelines.SKY);
			RenderSystem.bindDefaultUniforms(pass);
			pass.setUniform("DynamicTransforms", topDiscUbo);
			pass.setVertexBuffer(0, sky.ephemera$topSkyBuffer().slice());
			pass.draw(10, 1, 0, 0);

			// Sunrise / sunset fan
			if (sunriseUbo != null) {
				pass.setPipeline(RenderPipelines.SUNRISE_SUNSET);
				pass.setUniform("DynamicTransforms", sunriseUbo);
				pass.setVertexBuffer(0, sky.ephemera$sunriseBuffer().slice());
				pass.draw(18, 1, 0, 0);
			}

			// Sun + Moon share CELESTIAL pipeline, Sampler0 (celestialsAtlas), and index buffer!
			pass.setPipeline(RenderPipelines.CELESTIAL);
			pass.bindTexture("Sampler0", celestials.getTextureView(), celestials.getSampler());
			pass.setIndexBuffer(indexBuf, indexType);

			pass.setUniform("DynamicTransforms", sunUbo);
			pass.setVertexBuffer(0, sky.ephemera$sunBuffer().slice());
			pass.drawIndexed(6, 1, 0, 0, 0);

			pass.setUniform("DynamicTransforms", moonUbo);
			pass.setVertexBuffer(0, sky.ephemera$moonBuffer().slice());
			pass.drawIndexed(6, 1, 0, state.moonPhase.index() * 4, 0);

			// Stars
			if (drawStars) {
				pass.setPipeline(RenderPipelines.STARS);
				pass.setUniform("DynamicTransforms", starsUbo);
				pass.setVertexBuffer(0, sky.ephemera$starBuffer().slice());
				pass.drawIndexed(starIndexCount, 1, 0, 0, 0);
			}

			// Bottom dark disc
			if (darkDiscUbo != null) {
				pass.setPipeline(RenderPipelines.SKY);
				pass.setUniform("DynamicTransforms", darkDiscUbo);
				pass.setVertexBuffer(0, sky.ephemera$bottomSkyBuffer().slice());
				pass.draw(10, 1, 0, 0);
			}
		}

		ci.cancel();
	}
}
