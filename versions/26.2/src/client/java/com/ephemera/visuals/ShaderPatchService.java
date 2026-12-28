package com.ephemera.visuals;

import com.ephemera.EphemeraClient;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.core.visuals.ShaderSourcePatcher;
import com.ephemera.render.backend.VulkanModernCapabilities;
import com.ephemera.render.terrain.gl.GlSingleMdiTerrain;
import com.mojang.blaze3d.shaders.ShaderType;
import net.minecraft.resources.Identifier;

/**
 * Applies the smooth-fog / dithering / horizon patches to core fragment shader sources as they
 * are handed to the GPU backend (OpenGL and Vulkan both go through the same source provider),
 * plus the OpenGL single multi-draw batch lookup and the near-chunk fade ramp to
 * {@code core/terrain}, gradient-only dithering to {@code core/position_color}, and distance fade
 * dithering to {@code core/rendertype_clouds}.
 * Config changes take effect the next time shaders compile (resource reload, F3+T).
 */
public final class ShaderPatchService {
	private static boolean failureLogged;

	private ShaderPatchService() {}

	/** True when 26.2's near-chunk fade fragment fix should be applied (always unless an external shader pack is active; no-op at visibility 1.0). */
	static boolean nearFadePatchEnabled(boolean externalShadersActive) {
		return !externalShadersActive;
	}

	public static String patch(Identifier id, ShaderType type, String source) {
		if (source == null || !id.getPath().startsWith("core/")) {
			return source;
		}
		try {
			VisualsRuntime.init();
			// Read shader-pack state live so a pack enabled moments ago never gets patched core shaders.
			VisualsRuntime.syncExternalShadersForCompile();
			if ("minecraft".equals(id.getNamespace()) && "core/terrain".equals(id.getPath())) {
				// The fragment half reads a varying only the patched vertex stage writes, so it is
				// applied only when this pipeline's own vertex stage (compiled first) was patched.
				boolean singleMdi = GlSingleMdiTerrain.compilingTerrainProgram() && GlSingleMdiTerrain.shouldPatchShaders();
				// Both stages derive the held-light Globals members from this one gate, never from
				// compile order, so their UBO declarations always match (OpenGL rejects programs
				// whose block declarations differ across stages; Vulkan tolerates the gap).
				boolean heldLight = VisualsRuntime.heldWorldLightTerrainShader();
				if (type == ShaderType.VERTEX) {
					String patched = singleMdi ? ShaderSourcePatcher.patchGlSingleMdiVertex(source, GlSingleMdiTerrain.maxEntries()) : source;
					GlSingleMdiTerrain.recordVertexPatched(patched != source);
					if (heldLight) {
						String withLight = ShaderSourcePatcher.patchExpandedTerrainHeldLightVertex(patched);
						// Fail-soft: a resource pack that rewrote the lightmap expression keeps its
						// vanilla body, but still carries the (unused) Globals members and the
						// (zeroed) held-light varyings the fragment reads.
						patched = withLight != patched ? withLight : ShaderSourcePatcher.patchTerrainHeldLightVaryingsFallback(
							ShaderSourcePatcher.patchGlobalsForHeldLight(patched));
					}
					return patched;
				}
				if (type == ShaderType.FRAGMENT) {
					String patched = singleMdi && GlSingleMdiTerrain.shouldPatchFragment()
						? ShaderSourcePatcher.patchGlSingleMdiFragment(source) : source;
					GlSingleMdiTerrain.recordFragmentPatched(patched != source);
					if (heldLight) {
						// Directional held light: fades it on faces turned away from the player.
						patched = ShaderSourcePatcher.patchTerrainHeldLightFragment(ShaderSourcePatcher.patchGlobalsForHeldLight(patched));
					}
					// After the single multi-draw patch so its visibility anchor is still vanilla
					// (the near-fade rewrite keeps the visibility argument last either way).
					if (nearFadePatchEnabled(VisualsRuntime.externalShadersActive())) {
						patched = ShaderSourcePatcher.patchNearChunkFadeFragment(patched);
						patched = ShaderSourcePatcher.patchTerrainSampling(patched, VulkanModernCapabilities.useLinearTerrainMips());
					}
					source = patched;
				}
			}
			if (type != ShaderType.FRAGMENT) {
				return source;
			}
			EphemeraConfig cfg = VisualsRuntime.cfg();
			if ("minecraft".equals(id.getNamespace()) && "core/position_color".equals(id.getPath())) {
				// Sunrise/sunset fan: dither only where the interpolated color varies.
				return VisualsRuntime.gradientDithering()
					? ShaderSourcePatcher.patchGradientOnlyFragment(source, cfg.visualDitherStrength) : source;
			}
			if ("minecraft".equals(id.getNamespace()) && "core/rendertype_clouds".equals(id.getPath()) && VisualsRuntime.gradientDithering()) {
				// Breaks up the banded rings of the long cloud distance fade; the fog patch below still applies.
				source = ShaderSourcePatcher.patchCloudFadeDither(source, cfg.visualDitherStrength);
			}
			ShaderSourcePatcher.Options options = new ShaderSourcePatcher.Options(
				VisualsRuntime.smoothFog(),
				VisualsRuntime.gradientDithering(),
				cfg.visualDitherStrength,
				VisualsRuntime.atmosphericHorizon()
			);
			if (!options.any()) {
				return source;
			}
			ShaderSourcePatcher.Result result = ShaderSourcePatcher.patch(source, options);
			if (result.changed()) {
				EphemeraClient.LOGGER.debug("Patched shader {} (smoothFog={}, applyFog={})", id, result.smoothFogApplied(), result.applyFogRewritten());
			}
			return result.source();
		} catch (RuntimeException e) {
			if (!failureLogged) {
				failureLogged = true;
				EphemeraClient.LOGGER.warn("Shader patching failed for {}; using vanilla source: {}", id, e.toString());
				MixinHealth.recordFailed("ShaderSourceMixin", e.toString());
			}
			return source;
		}
	}
}
