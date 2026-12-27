package com.ephemera.visuals;

import com.ephemera.EphemeraCommon;
import com.ephemera.api.EphemeraApi;
import com.ephemera.api.EphemeraShaderHooks;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.core.visuals.StandDownPolicy;
import com.ephemera.platform.RenderPlatform;
import net.fabricmc.loader.api.FabricLoader;

/**
 * Single gate for every visual feature: config flag AND no external shader pack AND no
 * competing mod already providing the same feature. Gate values are recomputed at most every
 * 100 ms (or on {@link #invalidate()}) so per-entity and per-quad callers pay one volatile read.
 */
public final class VisualsRuntime {
	private static final String[] DYNAMIC_LIGHT_MODS = {
		"lambdynlights", "lambdynlights_api", "dynamiclights", "ryoamiclights",
		"sodiumdynamiclights", "lucent", "shimmer", "tschipcraft_dynamiclights", "optifabric"
	};
	private static final String[] TERRAIN_SHADER_CONFLICT_MODS = {
		"sodium", "vulkanmod", "canvas", "nvidium", "optifabric"
	};
	private static final String DYNAMIC_LIGHT_COMPETITOR_ID = firstLoaded(DYNAMIC_LIGHT_MODS);
	private static final String TERRAIN_SHADER_CONFLICT_ID = firstLoaded(TERRAIN_SHADER_CONFLICT_MODS);
	private static final boolean DYNAMIC_LIGHT_COMPETITOR = DYNAMIC_LIGHT_COMPETITOR_ID != null;
	private static final long GATE_TTL_NS = 100_000_000L;

	/** How much farther underwater fog reaches when underwater clarity is on. */
	public static final float UNDERWATER_CLARITY_SCALE = 1.45f;

	private record Gates(
		boolean external,
		boolean smoothFog,
		boolean gradientDithering,
		boolean atmosphericHorizon,
		boolean underwaterClarity,
		boolean dynamicLights,
		boolean heldWorldLight,
		boolean smoothChunkFade,
		boolean smoothEntityLighting,
		boolean smoothLightmap,
		boolean enhancedAmbientOcclusion,
		int anisotropy
	) {}

	private static volatile Gates gates;
	private static volatile long gatesAtNs;
	private static volatile int gateVersion;
	private static volatile boolean compiledUnderPack;
	/** Block-atlas anisotropy last applied from {@link #tickFrame}; render thread only. */
	private static int frameAnisotropy = Integer.MIN_VALUE;

	private VisualsRuntime() {}

	/** Safe to call from any mixin or screen. Installs the Iris hooks on first use if nobody has yet. */
	public static void init() {
		IrisCompatService.init();
	}

	/** Monotonic version incremented whenever cached visual gates are recomputed or invalidated. */
	public static int gateVersion() {
		return gateVersion;
	}

	/** Forces the next gate read to re-evaluate config and shader-pack state. */
	public static void invalidate() {
		gatesAtNs = 0L;
		gates = null;
		gateVersion++;
	}

	/**
	 * Refreshes config gates every 100 ms and shader transitions immediately; called once per frame on the render thread.
	 * Re-applies the block atlas sampler when effective anisotropy changes (e.g. an Iris shader
	 * pack was toggled), so the atlas never keeps Ephemera's AF under a pack or loses it after one.
	 */
	public static void tickFrame(long nowNs) {
		Gates current = gates;
		// A toggle can happen between any two frames, including during a resource reload.
		boolean iris = IrisCompatService.INSTANCE.installed();
		boolean active = iris && liveShaderPack();
		if (current == null || (iris && current.external() != active) || nowNs - gatesAtNs > GATE_TTL_NS) {
			current = compute();
			gates = current;
			gatesAtNs = nowNs;
			gateVersion++;
		}
		int anisotropy = current.anisotropy();
		if (anisotropy != frameAnisotropy) {
			boolean firstFrame = frameAnisotropy == Integer.MIN_VALUE;
			frameAnisotropy = anisotropy;
			if (!firstFrame || current.external()) {
				try {
					RenderPlatform.refreshBlockAtlasAnisotropy();
				} catch (RuntimeException ignored) {
				}
			}
		}
	}

	/**
	 * Called at shader-compilation time: reads external shader-pack state live (bypassing the
	 * hook's poll cache and this class's gate TTL) and drops stale gates when it flipped, so an
	 * Iris pack activated moments ago never sees Ephemera-patched core shaders.
	 */
	public static void syncExternalShadersForCompile() {
		if (refreshShaderPack()) compiledUnderPack = true;
	}

	/** Refreshing a menu must not count as compiling a shader. */
	public static boolean refreshShaderPack() {
		boolean live = liveShaderPack();
		Gates current = gates;
		if (current == null || current.external() != live) {
			invalidate();
		}
		return live;
	}

	// An Iris toggle does not necessarily recompile the game's core programs. Offer the
	// normal settings reload rather than interrupting a frame when a keybind turns Iris off.
	public static boolean needsShaderRestore() {
		return compiledUnderPack && !liveShaderPack();
	}

	public static void shaderReloadComplete() {
		if (!liveShaderPack()) compiledUnderPack = false;
	}

	private static boolean liveShaderPack() {
		EphemeraShaderHooks hooks = hooks();
		return hooks instanceof IrisCompatService iris
			? iris.isExternalShaderPackActiveLive()
			: hooks.isExternalShaderPackActive();
	}

	public static EphemeraConfig cfg() {
		return EphemeraCommon.config();
	}

	public static EphemeraShaderHooks hooks() {
		EphemeraApi.Service service = EphemeraApi.currentRegistration().service();
		EphemeraShaderHooks hooks = service == null ? null : service.shaders();
		return hooks != null ? hooks : IrisCompatService.INSTANCE;
	}

	public static boolean externalShadersActive() {
		return hooks().isExternalShaderPackActive();
	}

	public static boolean smoothFog() {
		return gates().smoothFog();
	}

	public static boolean gradientDithering() {
		return gates().gradientDithering();
	}

	public static boolean atmosphericHorizon() {
		return gates().atmosphericHorizon();
	}

	public static boolean underwaterClarity() {
		return gates().underwaterClarity();
	}

	public static boolean dynamicLights() {
		return gates().dynamicLights();
	}

	/**
	 * True when Ephemera's optional held-item world (terrain) light is active and not standing down
	 * for external shader packs, dynamic-lighting mods, or terrain-rendering replacements.
	 */
	public static boolean heldWorldLight() {
		return gates().heldWorldLight();
	}

	/**
	 * True when the standard {@code core/terrain} vertex shader may be patched to read
	 * {@code EphemeraHeldLightPos}/{@code EphemeraHeldLightParam} from {@code uniform Globals}.
	 * Requires {@code GlobalSettingsUniformMixin} to have applied so the UBO carries those fields.
	 */
	public static boolean heldWorldLightTerrainShader() {
		return heldWorldLight() && MixinHealth.applied().contains("GlobalSettingsUniformMixin");
	}

	/** Stand-down reason for Entity Dynamic Lights when enabled in config, or {@code null}. */
	public static StandDownPolicy.Reason dynamicLightsStandDown() {
		return StandDownPolicy.dynamicLights(
			cfg().visualDynamicLights,
			externalShadersActive(),
			DYNAMIC_LIGHT_COMPETITOR_ID,
			hooks().ownsDynamicLighting()
		);
	}

	/** Stand-down reason for Held World Light when enabled in config, or {@code null}. */
	public static StandDownPolicy.Reason heldWorldLightStandDown() {
		return StandDownPolicy.heldWorldLight(
			cfg().visualHeldWorldLight,
			externalShadersActive(),
			DYNAMIC_LIGHT_COMPETITOR_ID,
			TERRAIN_SHADER_CONFLICT_ID,
			hooks().ownsHeldWorldLight()
		);
	}

	/** Unconditional blocker preventing Entity Dynamic Lights from running (for disabling the UI toggle). */
	public static StandDownPolicy.Reason dynamicLightsBlocker() {
		return StandDownPolicy.blockerForDynamicLights(externalShadersActive(), DYNAMIC_LIGHT_COMPETITOR_ID);
	}

	/** Unconditional blocker preventing Held World Light from running (for disabling the UI toggle). */
	public static StandDownPolicy.Reason heldWorldLightBlocker() {
		return StandDownPolicy.blockerForHeldWorldLight(
			externalShadersActive(), DYNAMIC_LIGHT_COMPETITOR_ID, TERRAIN_SHADER_CONFLICT_ID);
	}

	/** Friendly Fabric display name for a competing mod id, falling back to the raw id. */
	public static String modDisplayName(String modId) {
		if (modId == null) {
			return "";
		}
		return FabricLoader.getInstance()
			.getModContainer(modId)
			.map(c -> c.getMetadata().getName())
			.filter(name -> name != null && !name.isBlank())
			.orElse(modId);
	}

	public static boolean smoothChunkFade() {
		return gates().smoothChunkFade();
	}

	public static boolean smoothEntityLighting() {
		return gates().smoothEntityLighting();
	}

	public static boolean smoothLightmap() {
		return gates().smoothLightmap();
	}

	public static boolean enhancedAmbientOcclusion() {
		return gates().enhancedAmbientOcclusion();
	}

	/** Effective anisotropy for the block atlas: 0 means leave the vanilla sampler alone. */
	public static int anisotropy() {
		return gates().anisotropy();
	}

	private static Gates gates() {
		Gates current = gates;
		if (current != null) {
			return current;
		}
		long now = System.nanoTime();
		current = compute();
		gates = current;
		gatesAtNs = now;
		gateVersion++;
		return current;
	}

	private static Gates compute() {
		EphemeraConfig c = cfg();
		EphemeraShaderHooks hooks = hooks();
		boolean external = hooks.isExternalShaderPackActive();
		boolean heldWorld = c.visualHeldWorldLight
			&& !external
			&& !DYNAMIC_LIGHT_COMPETITOR
			&& TERRAIN_SHADER_CONFLICT_ID == null
			&& hooks.ownsHeldWorldLight();
		return new Gates(
			external,
			!external && hooks.ownsSmoothFog(),
			!external && hooks.ownsGradientDithering(),
			c.visualAtmosphericHorizon && !external,
			c.visualUnderwaterClarity && !external,
			!external && !DYNAMIC_LIGHT_COMPETITOR && hooks.ownsDynamicLighting(),
			heldWorld,
			c.visualSmoothChunkFade && !external,
			c.visualSmoothEntityLighting && !external && !DYNAMIC_LIGHT_COMPETITOR,
			c.visualSmoothLightmap && !external,
			c.visualEnhancedAmbientOcclusion && !external,
			c.visualCrispMipmaps && !external ? c.visualAnisotropicLevel : 0
		);
	}

	private static String firstLoaded(String[] ids) {
		FabricLoader loader = FabricLoader.getInstance();
		for (String id : ids) {
			if (loader.isModLoaded(id)) {
				return id;
			}
		}
		return null;
	}
}
