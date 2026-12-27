package com.ephemera.visuals;

import com.ephemera.EphemeraClient;
import com.ephemera.EphemeraCommon;
import com.ephemera.api.EphemeraShaderHooks;
import com.ephemera.core.config.EphemeraConfig;
import net.fabricmc.loader.api.FabricLoader;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Detects an active Iris / Oculus shader pack through its public v0 API via reflection, with no
 * compile-time dependency. While a pack is active every Ephemera visual stands down so the pack
 * owns fog, dithering, lighting, and the core shaders outright.
 */
public final class IrisCompatService implements EphemeraShaderHooks {
	private static final String[] MOD_IDS = {"iris", "oculus"};
	private static final String API_CLASS = "net.irisshaders.iris.api.v0.IrisApi";
	private static final long POLL_INTERVAL_NS = 250_000_000L;

	public static final IrisCompatService INSTANCE = new IrisCompatService();

	private static volatile boolean registered;

	private final boolean installed = shaderModLoaded();
	private final MethodHandle isShaderPackInUse;
	private final MethodHandle shadowPass;
	private final MethodHandle openScreen;
	private final IrisShadowPolicy vanillaShadows;
	private volatile boolean cachedActive;
	private volatile long cachedAtNs;
	private volatile boolean cacheInitialized;

	private IrisCompatService() {
		MethodHandle instance = null;
		if (installed) {
			try {
				Class<?> api = Class.forName(API_CLASS, false, IrisCompatService.class.getClassLoader());
				instance = MethodHandles.publicLookup().findStatic(api, "getInstance", MethodType.methodType(api));
			} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
				EphemeraClient.LOGGER.warn("Iris API unavailable, leaving visual effects to Iris", e);
			}
		}
		vanillaShadows = instance == null ? null : IrisShadowPolicy.find();
		isShaderPackInUse = bind(instance, "isShaderPackInUse", MethodType.methodType(boolean.class));
		shadowPass = bind(instance, "isRenderingShadowPass", MethodType.methodType(boolean.class));
		openScreen = bind(instance, "openMainIrisScreenObj", MethodType.methodType(Object.class, Object.class));
	}

	// Bind independently. A missing menu must never disable pack or shadow detection.
	private static MethodHandle bind(MethodHandle getter, String method, MethodType type) {
		if (getter == null) return null;
		try {
			MethodHandle target = MethodHandles.publicLookup().findVirtual(getter.type().returnType(), method, type);
			return MethodHandles.collectArguments(target, 0, getter);
		} catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
			EphemeraClient.LOGGER.warn("Iris API method {} unavailable: {}", method, e.toString());
			return null;
		}
	}

	public boolean installed() {
		return installed;
	}

	/** The light and the player see different geometry, even within a single frame. */
	public boolean renderingShadowPass() {
		if (!installed) return false;
		if (shadowPass == null) return isExternalShaderPackActive();
		try {
			return (boolean) shadowPass.invokeExact();
		} catch (Throwable ignored) {
			return true;
		}
	}

	/** Only skip work that the current Iris pipeline explicitly discards. */
	public boolean suppressesVanillaEntityShadows() {
		return vanillaShadows != null && vanillaShadows.suppressed();
	}

	public boolean hasShaderMenu(String backend) {
		// Older Iris releases load on Vulkan but only support packs on OpenGL.
		return openScreen != null && ("OpenGL".equals(backend) || ("Vulkan".equals(backend)
			&& IrisCompatService.class.getResource("/net/irisshaders/iris/vulkan/VulkanRenderBackend.class") != null));
	}

	public Object shaderMenu(Object parent) {
		if (openScreen == null) return null;
		try {
			return (Object) openScreen.invokeExact(parent);
		} catch (Throwable e) {
			EphemeraClient.LOGGER.warn("Could not open Iris shader packs", e);
			return null;
		}
	}

	/** Idempotent. Installs this service as Ephemera's shader coordination hooks. */
	public static void init() {
		if (registered) {
			return;
		}
		registered = true;
		EphemeraClient.setShaderHooks(INSTANCE);
	}

	private static boolean shaderModLoaded() {
		FabricLoader loader = FabricLoader.getInstance();
		for (String id : MOD_IDS) {
			if (loader.isModLoaded(id)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Live render-thread check bypassing the 250 ms poll cache so shader-pack activations take
	 * effect immediately at pass/frame boundaries. Constant {@code false} when neither Iris nor
	 * Oculus is installed.
	 */
	public boolean isExternalShaderPackActiveLive() {
		if (isShaderPackInUse == null) return installed;
		boolean active;
		try {
			active = (boolean) isShaderPackInUse.invokeExact();
		} catch (Throwable ignored) {
			active = true;
		}
		// GL pass setup calls this frequently. Publish only transitions on the hot path.
		if (!cacheInitialized || cachedActive != active) {
			cachedActive = active;
			cachedAtNs = System.nanoTime();
			cacheInitialized = true;
		}
		return active;
	}

	@Override
	public boolean isExternalShaderPackActive() {
		if (isShaderPackInUse == null) return installed;
		long now = System.nanoTime();
		if (cacheInitialized && now - cachedAtNs < POLL_INTERVAL_NS) return cachedActive;
		boolean active = isExternalShaderPackActiveLive();
		cachedAtNs = now;
		return active;
	}

	@Override
	public boolean ownsSmoothFog() {
		return config().visualSmoothFog && !isExternalShaderPackActive();
	}

	@Override
	public boolean ownsGradientDithering() {
		return config().visualGradientDithering && !isExternalShaderPackActive();
	}

	@Override
	public boolean ownsDynamicLighting() {
		return config().visualDynamicLights && !isExternalShaderPackActive();
	}

	@Override
	public boolean ownsHeldWorldLight() {
		return config().visualHeldWorldLight && !isExternalShaderPackActive();
	}

	private static EphemeraConfig config() {
		return EphemeraCommon.config();
	}
}
