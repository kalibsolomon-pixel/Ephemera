package com.ephemera;

import com.ephemera.api.EphemeraApi;
import com.ephemera.api.EphemeraCapabilities;
import com.ephemera.api.EphemeraShaderHooks;
import com.ephemera.api.EphemeraVisibilityProvider;
import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.culling.EphemeraVisibilityService;
import com.ephemera.render.gui.GuiFeatures;
import com.ephemera.render.pacing.CaptureOptimizationService;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.visuals.IrisCompatService;
import java.util.Map;
import java.util.function.BooleanSupplier;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;

/** The OpenGL client keeps vanilla world rendering and shader ownership. */
public final class EphemeraClient implements ClientModInitializer, EphemeraApi.Service, EphemeraShaderHooks {
	public static final Logger LOGGER = EphemeraCommon.LOGGER;
	static final String SHARE_FRAME_PACER = "ephemera:frame_pacer";
	private static volatile EphemeraShaderHooks shaderHooks = IrisCompatService.INSTANCE;

	public static void setShaderHooks(EphemeraShaderHooks hooks) {
		shaderHooks = hooks != null ? hooks : IrisCompatService.INSTANCE;
	}

	private static EphemeraVisibilityProvider visibility;

	public static void setVisibilityProvider(EphemeraVisibilityProvider provider) {
		visibility = provider;
	}

	private final String version = FabricLoader.getInstance().getModContainer(EphemeraCommon.MOD_ID)
		.orElseThrow().getMetadata().getVersion().getFriendlyString();

	@Override
	public void onInitializeClient() {
		EphemeraVisibilityService.init();
		EphemeraApi.register(this);
		GuiFeatures.init();
		Win32DisplayRuntime.init();
		CaptureOptimizationService.init();
		FabricLoader.getInstance().getObjectShare().put(SHARE_FRAME_PACER, buildInputSamplingBridge());
		LOGGER.info("Ephemera {} initialized on OpenGL ({})", version, MixinHealth.summary());
	}

	/** Publishes input-sampling ownership and consumption handshake only, leaving legacy pacing ownership unchanged. */
	static Map<String, Object> buildInputSamplingBridge() {
		return Map.of(
			"ownsInputSampling", (BooleanSupplier) EphemeraPacerRuntime::ownsInputSampling,
			"onExternalInputConsumed", (Runnable) EphemeraPacerRuntime::onExternalInputConsumed
		);
	}

	@Override public String version() { return version; }

	@Override
	public EphemeraCapabilities capabilities() {
		var cfg = EphemeraCommon.config();
		return new EphemeraCapabilities(
			cfg.terrainEngineEnabled && MixinHealth.isApplied("ArenaDrawMixin"),
			cfg.entityOcclusionCulling && MixinHealth.isApplied("EntityOcclusionMixin"),
			cfg.blockEntityOcclusionCulling && MixinHealth.isApplied("BlockEntityOcclusionMixin"),
			MixinHealth.isApplied("ScreenRectangleFastMixin"),
			false,
			cfg.particleCulling && MixinHealth.isApplied("QuadParticleCullingMixin"),
			false, MixinHealth.isApplied("LightWorkMixin"),
			false, false, false, "OPENGL");
	}

	@Override public EphemeraVisibilityProvider visibility() { return visibility; }

	@Override public EphemeraShaderHooks shaders() { return this; }
	@Override public boolean isExternalShaderPackActive() {
		EphemeraShaderHooks current = shaderHooks;
		return current instanceof IrisCompatService iris
			? iris.isExternalShaderPackActiveLive() : current.isExternalShaderPackActive();
	}
	@Override public boolean ownsSmoothFog() { return false; }
	@Override public boolean ownsGradientDithering() { return false; }
	@Override public boolean ownsDynamicLighting() { return false; }
}
