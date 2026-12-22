package com.ephemera;

import com.ephemera.api.EphemeraApi;
import com.ephemera.api.EphemeraCapabilities;
import com.ephemera.api.EphemeraShaderHooks;
import com.ephemera.api.EphemeraVisibilityProvider;
import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.visuals.IrisCompatService;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;

/** The OpenGL client keeps vanilla world rendering and shader ownership. */
public final class EphemeraClient implements ClientModInitializer, EphemeraApi.Service,
		EphemeraVisibilityProvider, EphemeraShaderHooks {
	public static final Logger LOGGER = EphemeraCommon.LOGGER;
	private static volatile EphemeraShaderHooks shaderHooks = IrisCompatService.INSTANCE;

	public static void setShaderHooks(EphemeraShaderHooks hooks) {
		shaderHooks = hooks != null ? hooks : IrisCompatService.INSTANCE;
	}

	private final String version = FabricLoader.getInstance().getModContainer(EphemeraCommon.MOD_ID)
		.orElseThrow().getMetadata().getVersion().getFriendlyString();

	@Override
	public void onInitializeClient() {
		EphemeraApi.register(this);
		LOGGER.info("Ephemera {} initialized on OpenGL ({})", version, MixinHealth.summary());
	}

	@Override public String version() { return version; }

	@Override
	public EphemeraCapabilities capabilities() {
		return new EphemeraCapabilities(
			false, false, false, MixinHealth.isApplied("ScreenRectangleFastMixin"),
			false, false, false, MixinHealth.isApplied("LightWorkMixin"),
			false, false, false, "OPENGL");
	}

	@Override public EphemeraVisibilityProvider visibility() { return this; }
	@Override public boolean isSectionVisible(int x, int y, int z) { return true; }
	@Override public boolean isBoxOccluded(double x0, double y0, double z0, double x1, double y1, double z1) { return false; }
	@Override public long terrainRevisionStamp() { return 0; }
	@Override public int visibleSectionCount() { return 0; }
	@Override public int occludedEntityCount() { return 0; }
	@Override public int occludedBlockEntityCount() { return 0; }

	@Override public EphemeraShaderHooks shaders() { return this; }
	@Override public boolean isExternalShaderPackActive() { return shaderHooks.isExternalShaderPackActive(); }
	@Override public boolean ownsSmoothFog() { return false; }
	@Override public boolean ownsGradientDithering() { return false; }
	@Override public boolean ownsDynamicLighting() { return false; }
}
