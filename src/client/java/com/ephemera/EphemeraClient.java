package com.ephemera;

import com.ephemera.api.EphemeraApi;
import com.ephemera.api.EphemeraCapabilities;
import com.ephemera.api.EphemeraSettingsBridge;
import com.ephemera.api.EphemeraShaderHooks;
import com.ephemera.api.EphemeraVisibilityProvider;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.diagnostics.MixinHealth;
import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.culling.EphemeraVisibilityService;
import com.ephemera.render.gui.GuiFeatures;
import com.ephemera.render.pacing.CaptureOptimizationService;
import com.ephemera.visuals.HeldWorldLightTracker;
import com.ephemera.visuals.IrisCompatService;
import com.mojang.blaze3d.systems.RenderSystem;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.color.ColorLerper;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.client.gui.screens.inventory.EffectsInInventory;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.gui.screens.recipebook.CraftingRecipeBookComponent;
import net.minecraft.client.gui.screens.recipebook.RecipeBookPage;
import net.minecraft.client.gui.screens.recipebook.RecipeButton;
import net.minecraft.client.resources.sounds.BeeAggressiveSoundInstance;
import net.minecraft.client.resources.sounds.BeeFlyingSoundInstance;
import net.minecraft.client.resources.sounds.MinecartSoundInstance;
import java.lang.invoke.MethodHandles;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class EphemeraClient implements ClientModInitializer {
	public static final Logger LOGGER = LoggerFactory.getLogger("EphemeraClient");

	public record ShaderHookSnapshot(EphemeraShaderHooks hooks, long generation) {}

	private static volatile EphemeraVisibilityProvider visibilityProvider = NoopVisibilityProvider.INSTANCE;
	private static final AtomicReference<ShaderHookSnapshot> SHADER_HOOKS =
		new AtomicReference<>(new ShaderHookSnapshot(DefaultShaderHooks.INSTANCE, 0L));
	private static volatile EphemeraApi.Service ownApiService;
	private static volatile String activeBackend = "UNKNOWN";

	@Override
	public void onInitializeClient() {
		EphemeraConfig cfg = EphemeraCommon.config();
		String version = FabricLoader.getInstance()
			.getModContainer(EphemeraCommon.MOD_ID)
			.map(c -> c.getMetadata().getVersion().getFriendlyString())
			.orElse("1.0.0");

		EphemeraSettingsBridge settingsBridge = EphemeraClientBridge.register(version, EphemeraClient::resolveBackend);

		EphemeraApi.Service service = new EphemeraApi.Service() {
			@Override
			public String version() {
				return version;
			}

			@Override
			public EphemeraCapabilities capabilities() {
				return new EphemeraCapabilities(
					cfg.terrainEngineEnabled,
					cfg.entityOcclusionCulling,
					cfg.blockEntityOcclusionCulling,
					cfg.guiLayerIndexing || cfg.guiAnimatedItemBaking,
					cfg.guiFastLtrText || cfg.guiMergeTextDecorations,
					cfg.particleCulling,
					cfg.backendGlDispatchCache || cfg.backendVulkanDispatchCache,
					cfg.engineFastLighting,
					cfg.visualSmoothFog && !SHADER_HOOKS.get().hooks().isExternalShaderPackActive(),
					cfg.visualGradientDithering && !SHADER_HOOKS.get().hooks().isExternalShaderPackActive(),
					cfg.visualDynamicLights && !SHADER_HOOKS.get().hooks().isExternalShaderPackActive(),
					resolveBackend()
				);
			}

			@Override
			public EphemeraVisibilityProvider visibility() {
				return visibilityProvider;
			}

			@Override
			public EphemeraShaderHooks shaders() {
				return SHADER_HOOKS.get().hooks();
			}

			@Override
			public EphemeraSettingsBridge settings() {
				return settingsBridge;
			}
		};
		ownApiService = service;
		EphemeraApi.register(service);

		IrisCompatService.init();
		EphemeraVisibilityService.init();
		GuiFeatures.init();
		Win32DisplayRuntime.init();
		CaptureOptimizationService.init();
		prepareEntityRendering(cfg);
		if (cfg.guiLayerIndexing) prepareInventoryRendering();

		if (cfg.engineWorkerPriorityIsolation) {
			try {
				Thread.currentThread().setPriority(Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 1));
			} catch (SecurityException ignored) {
			}
		}

		LOGGER.info("Ephemera {} initialized ({})", version, MixinHealth.summary());
	}

	// Link the dye palette and optional light probe while loading. Their first use
	// otherwise builds lambdas during a visible frame as entities enter view.
	private static void prepareEntityRendering(EphemeraConfig cfg) {
		var lookup = MethodHandles.lookup();
		try {
			lookup.ensureInitialized(ColorLerper.Type.class);
			if (cfg.visualHeldWorldLight) lookup.ensureInitialized(HeldWorldLightTracker.class);
			// ClientPacketListener constructs these on the render thread as entities arrive.
			lookup.ensureInitialized(MinecartSoundInstance.class);
			lookup.ensureInitialized(BeeFlyingSoundInstance.class);
			lookup.ensureInitialized(BeeAggressiveSoundInstance.class);
		} catch (IllegalAccessException unavailable) {
			LOGGER.debug("Deferring entity initialization to first use", unavailable);
		}
	}

	// Opening the inventory loads the Creative screen even in Survival. Run Fabric's
	// transforms now, without initializing recipe tabs before item components are bound.
	private static void prepareInventoryRendering() {
		var lookup = MethodHandles.lookup();
		try {
			lookup.accessClass(CreativeModeInventoryScreen.class);
			lookup.accessClass(InventoryScreen.class);
			lookup.accessClass(CraftingRecipeBookComponent.class);
			lookup.accessClass(RecipeBookPage.class);
			lookup.accessClass(RecipeButton.class);
			lookup.accessClass(EffectsInInventory.class);
		} catch (IllegalAccessException unavailable) {
			LOGGER.debug("Deferring inventory initialization to first use", unavailable);
		}
	}

	private static String resolveBackend() {
		String cur = activeBackend;
		if (!"UNKNOWN".equals(cur)) {
			return cur;
		}
		try {
			var dev = RenderSystem.tryGetDevice();
			if (dev != null) {
				String info = String.valueOf(dev.getDeviceInfo());
				String detected = info.toUpperCase().contains("VULKAN") ? "VULKAN" : "OPENGL";
				activeBackend = detected;
				return detected;
			}
		} catch (Throwable ignored) {}
		return cur;
	}

	public static void setVisibilityProvider(EphemeraVisibilityProvider provider) {
		visibilityProvider = provider != null ? provider : NoopVisibilityProvider.INSTANCE;
	}

	public static void setShaderHooks(EphemeraShaderHooks hooks) {
		EphemeraShaderHooks resolved = hooks != null ? hooks : DefaultShaderHooks.INSTANCE;
		SHADER_HOOKS.updateAndGet(prev -> new ShaderHookSnapshot(resolved, prev.generation() + 1L));
	}

	public static ShaderHookSnapshot currentShaderHookSnapshot() {
		return SHADER_HOOKS.get();
	}

	/**
	 * Live, allocation-free shader-pack active check using atomic API and shader-hook snapshots.
	 * Resolves the active {@link EphemeraShaderHooks} first so even a custom service delegating
	 * to {@link IrisCompatService#INSTANCE} queries Iris live rather than the 250 ms poll cache.
	 */
	public static boolean isExternalShaderPackActiveLive(EphemeraApi.Registration apiReg, ShaderHookSnapshot hookSnap) {
		EphemeraApi.Service svc = apiReg != null ? apiReg.service() : null;
		EphemeraShaderHooks hooks = (svc != null && svc != ownApiService)
			? svc.shaders()
			: (hookSnap != null ? hookSnap.hooks() : DefaultShaderHooks.INSTANCE);
		if (hooks == null || hooks == DefaultShaderHooks.INSTANCE) {
			return false;
		}
		if (hooks == IrisCompatService.INSTANCE) {
			return IrisCompatService.INSTANCE.isExternalShaderPackActiveLive();
		}
		return hooks.isExternalShaderPackActive();
	}

	public static boolean isExternalShaderPackActiveLive() {
		return isExternalShaderPackActiveLive(EphemeraApi.currentRegistration(), SHADER_HOOKS.get());
	}

	public static void setActiveBackend(String backend) {
		activeBackend = backend != null ? backend : "UNKNOWN";
	}

	private enum NoopVisibilityProvider implements EphemeraVisibilityProvider {
		INSTANCE;

		@Override public boolean isSectionVisible(int sectionX, int sectionY, int sectionZ) { return true; }
		@Override public boolean isBoxOccluded(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) { return false; }
		@Override public long terrainRevisionStamp() { return 0L; }
		@Override public int visibleSectionCount() { return 0; }
		@Override public int occludedEntityCount() { return 0; }
		@Override public int occludedBlockEntityCount() { return 0; }
	}

	private enum DefaultShaderHooks implements EphemeraShaderHooks {
		INSTANCE;

		@Override public boolean isExternalShaderPackActive() { return false; }
		@Override public boolean ownsSmoothFog() { return EphemeraCommon.config().visualSmoothFog; }
		@Override public boolean ownsGradientDithering() { return EphemeraCommon.config().visualGradientDithering; }
		@Override public boolean ownsDynamicLighting() { return EphemeraCommon.config().visualDynamicLights; }
	}
}
