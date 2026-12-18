package com.ephemera.visuals;

import com.ephemera.EphemeraClient;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.core.visuals.ShaderSourcePatcher;
import com.mojang.renderpearl.api.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.resources.Identifier;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.ShadercIncludeResult;

/**
 * 26.3 shader patching via RenderPearl's unified {@code GlslCompiler} include path.
 *
 * <p>In 26.3 both OpenGL and Vulkan compile GLSL through {@code GlslCompiler} (shaderc), which
 * resolves {@code #include <minecraft:fog.glsl>} via {@link ShaderSource#getInclude}. Intercepting
 * {@code minecraft:fog.glsl} exclusively during {@link ShaderType#FRAGMENT} compilation of
 * {@code core/*} shaders applies smooth fog, gradient dithering, and atmospheric horizon across
 * both backends without ever introducing fragment-only builtins ({@code gl_FragCoord}) into
 * vertex shaders.
 *
 * <p>Only patched Java text is cached (in a small bounded LRU); native {@code CachedIncludeSource}
 * structs are owned per compilation call and freed immediately once shaderc finishes compiling.
 */
public final class ShaderPatchService {
	private static final int MAX_TEXT_CACHE_ENTRIES = 32;
	private static final String UNCHANGED_SENTINEL = new String("");

	private static final Map<IncludeKey, String> PATCHED_TEXT_CACHE = new LinkedHashMap<>(16, 0.75f, true) {
		@Override
		protected boolean removeEldestEntry(Map.Entry<IncludeKey, String> eldest) {
			return size() > MAX_TEXT_CACHE_ENTRIES;
		}
	};
	private static volatile boolean failureLogged;

	private record IncludeKey(String rawSource, ShaderSourcePatcher.Options options, boolean heldWorldLight, boolean terrainSampling) {}

	private static String cachedTerrainVertexSource;
	private static boolean cachedTerrainVertexApplies;

	private ShaderPatchService() {}

	static String readInclude(long result) {
		// RenderPearl stores UTF-8 without a terminator. A NUL scan can append stale
		// shader text left in the allocation after a Video Settings resource reload.
		int length = Math.toIntExact(ShadercIncludeResult.ncontent_length(result));
		if (length <= 0) return "";
		long data = MemoryUtil.memGetAddress(result + ShadercIncludeResult.CONTENT);
		return data == 0 ? null : MemoryUtil.memUTF8(data, length);
	}

	public static String patchStageSource(String shaderName, ShaderType type, String source) {
		if (source == null || shaderName == null) {
			return source;
		}
		if (type == ShaderType.FRAGMENT && isMinecraftShader(shaderName, "core/position_color")) {
			return patchGradientStage(shaderName, source);
		}
		if (type == ShaderType.FRAGMENT && isMinecraftShader(shaderName, "core/clouds")) {
			return patchCloudStage(shaderName, source);
		}
		if (!isTerrainShader(shaderName) || (type != ShaderType.VERTEX && type != ShaderType.FRAGMENT)) {
			return source;
		}
		try {
			VisualsRuntime.init();
			// Read shader-pack state live so a pack enabled moments ago never gets patched core shaders.
			VisualsRuntime.syncExternalShadersForCompile();
			if (!VisualsRuntime.heldWorldLightTerrainShader()) {
				return source;
			}
			// The fragment's varyings and facing term sit behind a define that only the patched
			// globals.glsl include carries, and wrapForStage patches that include for the fragment
			// exactly when this vertex patch applies, so both stages always agree on the interface.
			return type == ShaderType.VERTEX
				? ShaderSourcePatcher.patchTerrainHeldLightVertex(source)
				: ShaderSourcePatcher.patchTerrainHeldLightFragment(source);
		} catch (RuntimeException e) {
			if (!failureLogged) {
				failureLogged = true;
				EphemeraClient.LOGGER.warn("Terrain held-light patching failed for {}; using vanilla source: {}", shaderName, e.toString());
				MixinHealth.recordFailed("ShaderSourceMixin", e.toString());
			}
			return source;
		}
	}

	public static ShaderSource wrapForStage(String shaderName, ShaderType type, String stageSource, ShaderSource delegate) {
		if (delegate == null || shaderName == null) {
			return delegate;
		}
		if (type == ShaderType.VERTEX && isTerrainShader(shaderName)
			&& stageSource != null && stageSource.contains(ShaderSourcePatcher.HELD_LIGHT_POS_UNIFORM)) {
			return new PatchedIncludeShaderSource(delegate, null, true, false, shaderName);
		}
		if (type != ShaderType.FRAGMENT || !isCoreShader(shaderName)) {
			return delegate;
		}
		VisualsRuntime.init();
		VisualsRuntime.syncExternalShadersForCompile();
		// Terrain fragment stages must resolve the same held-light Globals members the patched
		// vertex stage includes; OpenGL rejects programs whose Globals declarations differ across
		// stages. Harmless when the fragment never includes globals.glsl (the include is then
		// simply never requested).
		boolean terrain = isTerrainShader(shaderName);
		boolean heldLight = terrain && vertexHeldLightPatchApplies(delegate);
		boolean terrainSampling = terrain && !VisualsRuntime.externalShadersActive();
		EphemeraConfig cfg = VisualsRuntime.cfg();
		ShaderSourcePatcher.Options options = new ShaderSourcePatcher.Options(
			VisualsRuntime.smoothFog(),
			VisualsRuntime.gradientDithering(),
			cfg.visualDitherStrength,
			VisualsRuntime.atmosphericHorizon()
		);
		if (!options.any() && !heldLight && !terrainSampling) {
			return delegate;
		}
		return new PatchedIncludeShaderSource(delegate, options.any() ? options : null, heldLight, terrainSampling, shaderName);
	}

	/** Frees any native {@code CachedIncludeSource} entries created during a single compilation. */
	public static void releaseStageResources(ShaderSource shaderSource) {
		if (shaderSource instanceof PatchedIncludeShaderSource wrapper) {
			wrapper.releasePatchedIncludes();
		}
	}

	/** Drops cached patched Java strings on resource reload so old pack fog sources are not retained. */
	public static void clearTextCache() {
		synchronized (PATCHED_TEXT_CACHE) {
			PATCHED_TEXT_CACHE.clear();
			cachedTerrainVertexSource = null;
			cachedTerrainVertexApplies = false;
		}
	}

	private static boolean isCoreShader(String shaderName) {
		int colon = shaderName.indexOf(':');
		String path = colon >= 0 ? shaderName.substring(colon + 1) : shaderName;
		return path.startsWith("core/");
	}

	/**
	 * Gradient-only dithering for the {@code core/position_color} fragment stage (sunrise/sunset fan).
	 * The stage source carries no fog include, so it is patched directly rather than via an include.
	 */
	private static String patchGradientStage(String shaderName, String source) {
		try {
			VisualsRuntime.init();
			VisualsRuntime.syncExternalShadersForCompile();
			if (!VisualsRuntime.gradientDithering()) {
				return source;
			}
			return ShaderSourcePatcher.patchGradientOnlyFragment(source, VisualsRuntime.cfg().visualDitherStrength);
		} catch (RuntimeException e) {
			if (!failureLogged) {
				failureLogged = true;
				EphemeraClient.LOGGER.warn("Gradient dithering patch failed for {}; using vanilla source: {}", shaderName, e.toString());
				MixinHealth.recordFailed("ShaderSourceMixin", e.toString());
			}
			return source;
		}
	}

	/** Cloud distance fade dithering for the {@code core/clouds} fragment stage (patched directly, like position_color). */
	private static String patchCloudStage(String shaderName, String source) {
		try {
			VisualsRuntime.init();
			VisualsRuntime.syncExternalShadersForCompile();
			if (!VisualsRuntime.gradientDithering()) {
				return source;
			}
			return ShaderSourcePatcher.patchCloudFadeDither(source, VisualsRuntime.cfg().visualDitherStrength);
		} catch (RuntimeException e) {
			if (!failureLogged) {
				failureLogged = true;
				EphemeraClient.LOGGER.warn("Cloud fade dithering patch failed for {}; using vanilla source: {}", shaderName, e.toString());
				MixinHealth.recordFailed("ShaderSourceMixin", e.toString());
			}
			return source;
		}
	}

	private static boolean isTerrainShader(String shaderName) {
		return isMinecraftShader(shaderName, "core/terrain");
	}

	/** Matches {@code [minecraft:]<path>} with or without a {@code .vsh}/{@code .fsh} suffix. */
	private static boolean isMinecraftShader(String shaderName, String path) {
		int colon = shaderName.indexOf(':');
		String namespace = colon >= 0 ? shaderName.substring(0, colon) : "minecraft";
		String p = colon >= 0 ? shaderName.substring(colon + 1) : shaderName;
		return "minecraft".equals(namespace)
			&& (path.equals(p) || (path + ".vsh").equals(p) || (path + ".fsh").equals(p));
	}

	/**
	 * Mirrors the vertex-side decision in {@link #patchStageSource}: the fragment may only add the
	 * held-light Globals members when the vertex stage actually patched them (a resource pack that
	 * rewrote the vanilla lightmap expression leaves the vertex Globals vanilla, and GL requires
	 * identical UBO members across stages). Reads the vertex source through {@code delegate} so
	 * the decision does not depend on stage compilation order.
	 */
	private static boolean vertexHeldLightPatchApplies(ShaderSource delegate) {
		if (!VisualsRuntime.heldWorldLightTerrainShader()) {
			return false;
		}
		try {
			String vs = delegate.getShader(Identifier.fromNamespaceAndPath("minecraft", "core/terrain"), ShaderType.VERTEX);
			if (vs == null) {
				return false;
			}
			synchronized (PATCHED_TEXT_CACHE) {
				if (vs.equals(cachedTerrainVertexSource)) {
					return cachedTerrainVertexApplies;
				}
			}
			boolean applies = ShaderSourcePatcher.patchTerrainHeldLightVertex(vs) != vs;
			synchronized (PATCHED_TEXT_CACHE) {
				cachedTerrainVertexSource = vs;
				cachedTerrainVertexApplies = applies;
			}
			return applies;
		} catch (RuntimeException e) {
			return false;
		}
	}

	private static String resolvePatchedText(String rawText, ShaderSourcePatcher.Options options, boolean heldLightGlobals,
			boolean terrainSampling, String shaderName) {
		IncludeKey key = new IncludeKey(rawText, options, heldLightGlobals, terrainSampling);
		synchronized (PATCHED_TEXT_CACHE) {
			String cached = PATCHED_TEXT_CACHE.get(key);
			if (cached != null) {
				return cached == UNCHANGED_SENTINEL ? null : cached;
			}
		}
		String patched;
		if (terrainSampling) {
			String out = ShaderSourcePatcher.patchTerrainSampling(rawText);
			patched = out != rawText ? out : null;
		} else if (heldLightGlobals) {
			String out = ShaderSourcePatcher.patchGlobalsForHeldLight(rawText);
			patched = out != rawText ? out : null;
		} else {
			ShaderSourcePatcher.Result result = ShaderSourcePatcher.patch(rawText, options);
			if (result.changed()) {
				EphemeraClient.LOGGER.debug("Patched fog include for {} (smoothFog={}, applyFog={})",
					shaderName, result.smoothFogApplied(), result.applyFogRewritten());
				patched = result.source();
			} else {
				patched = null;
			}
		}
		String value = patched != null ? patched : UNCHANGED_SENTINEL;
		synchronized (PATCHED_TEXT_CACHE) {
			PATCHED_TEXT_CACHE.put(key, value);
		}
		return patched;
	}

	/** Resolves the terrain texture-sampling include patch (cached across all terrain shader variants). */
	private static String resolvePatchedTerrainSamplingText(String rawText) {
		return resolvePatchedText(rawText, null, false, true, "minecraft:core/terrain");
	}

	/** Resolves the held-light Globals include patch (cache key: options = null, heldLight = true). */
	private static String resolvePatchedGlobalsText(String rawText) {
		return resolvePatchedText(rawText, null, true, false, "minecraft:core/terrain");
	}

	/** Resolves the fog include patch (cache key: options, heldLight = false). */
	private static String resolvePatchedFogText(String rawText, ShaderSourcePatcher.Options options, String shaderName) {
		return resolvePatchedText(rawText, options, false, false, shaderName);
	}

	private static final class PatchedIncludeShaderSource implements ShaderSource {
		private final ShaderSource delegate;
		private final ShaderSourcePatcher.Options options;
		private final boolean heldLightGlobals;
		private final boolean terrainSampling;
		private final String shaderName;
		private final List<CachedIncludeSource> ownedIncludes = new ArrayList<>(1);

		PatchedIncludeShaderSource(ShaderSource delegate, ShaderSourcePatcher.Options options, boolean heldLightGlobals,
				boolean terrainSampling, String shaderName) {
			this.delegate = delegate;
			this.options = options;
			this.heldLightGlobals = heldLightGlobals;
			this.terrainSampling = terrainSampling;
			this.shaderName = shaderName;
		}

		@Override
		public String getShader(Identifier id, ShaderType type) {
			return delegate.getShader(id, type);
		}

		@Override
		public CachedIncludeSource getInclude(Identifier id) {
			CachedIncludeSource raw = delegate.getInclude(id);
			if (id == null || !"minecraft".equals(id.getNamespace())) {
				return raw;
			}
			boolean pathIsGlobals = "globals.glsl".equals(id.getPath());
			boolean sampleTerrain = terrainSampling && "texture_sampling.glsl".equals(id.getPath());
			boolean match = sampleTerrain || heldLightGlobals && pathIsGlobals
				|| options != null && "fog.glsl".equals(id.getPath());
			if (!match) {
				return raw;
			}
			if (raw == null || raw.includeResultPtr() == 0L) {
				return raw;
			}
			try {
				String rawText = readInclude(raw.includeResultPtr());
				if (rawText == null || rawText.isEmpty()) {
					return raw;
				}
				String patchedText;
				if (sampleTerrain) {
					patchedText = resolvePatchedTerrainSamplingText(rawText);
				} else if (heldLightGlobals && pathIsGlobals) {
					patchedText = resolvePatchedGlobalsText(rawText);
				} else if (options != null && "fog.glsl".equals(id.getPath())) {
					patchedText = resolvePatchedFogText(rawText, options, shaderName);
				} else {
					patchedText = null;
				}
				if (patchedText == null) {
					return raw;
				}
				CachedIncludeSource nativeInclude = CachedIncludeSource.create(id, patchedText);
				synchronized (ownedIncludes) {
					ownedIncludes.add(nativeInclude);
				}
				return nativeInclude;
			} catch (RuntimeException e) {
				if (!failureLogged) {
					failureLogged = true;
					EphemeraClient.LOGGER.warn("Shader patching failed for {}; using vanilla include: {}", shaderName, e.toString());
					MixinHealth.recordFailed("ShaderSourceMixin", e.toString());
				}
				return raw;
			}
		}

		void releasePatchedIncludes() {
			synchronized (ownedIncludes) {
				for (CachedIncludeSource inc : ownedIncludes) {
					try {
						inc.close();
					} catch (Throwable ignored) {
					}
				}
				ownedIncludes.clear();
			}
		}

		@Override
		public void close() {
			releasePatchedIncludes();
			delegate.close();
		}
	}
}
