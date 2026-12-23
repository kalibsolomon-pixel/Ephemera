package com.ephemera.visuals;

import com.ephemera.EphemeraClient;
import com.ephemera.core.render.GlVendor;
import com.ephemera.core.visuals.ShaderSourcePatcher;
import com.ephemera.mixin.client.visuals.AbstractTextureAccessor;
import com.mojang.blaze3d.opengl.GlSampler;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;

/**
 * Swaps the block atlas sampler for one with configurable anisotropic filtering, and raises the
 * anisotropy of the terrain sampler {@code LevelRenderer} owns (see
 * {@code LevelRendererAnisotropyMixin}), which is what chunk layers actually sample. The sampler is
 * created through Blaze3D, so the same code path serves OpenGL and native Vulkan; the requested
 * level is clamped to what the device reports. Samplers are cached per variant for the session.
 *
 * <p>When Ephemera's level is off (or an external shader pack is active) the atlas gets back the
 * exact sampler vanilla last assigned it, so vanilla's own filtering choice is never overwritten.
 */
public final class AnisotropyService {
	private record SamplerKey(int level, AddressMode u, AddressMode v, FilterMode mag, OptionalDouble maxLod) {}
	private static final Map<SamplerKey, GpuSampler> CACHE = new HashMap<>();
	private static GpuDevice cacheDevice;
	private static final int MAX_RETIRED = 64;
	/** Samplers this service closed itself; treated as closed on every backend. */
	private static final Set<GpuSampler> RETIRED = Collections.newSetFromMap(new IdentityHashMap<>());
	/** Per-backend closed-state probe: public {@code isClosed()} where present, else the private flag. */
	private static final ClassValue<MethodHandle> CLOSED_PROBE = new ClassValue<>() {
		@Override
		protected MethodHandle computeValue(Class<?> type) {
			return closedProbe(type);
		}
	};
	private static GpuSampler activeSampler;
	/** Last sampler assigned to the block atlas by vanilla (or another mod), restored when AF is off. */
	private static GpuSampler vanillaSampler;
	private static boolean failureLogged;
	/** The live terrain sampler has no anisotropy, on graphics that are slow with gradients. */
	private static boolean plainTerrain;
	/** Pending terrain-sampler rebuild requested by {@link #refreshBlockAtlas()}. */
	private static boolean terrainSamplerReset;

	private AnisotropyService() {}

	/** Sampler the block atlas should use right now, given the one it currently has. */
	public static GpuSampler resolve(GpuSampler current) {
		try {
			int requested = VisualsRuntime.anisotropy();
			GpuDevice device = RenderSystem.tryGetDevice();
			if (device == null || current == null) {
				return current;
			}
			if (device != cacheDevice) {
				CACHE.clear();
				RETIRED.clear();
				activeSampler = null;
				vanillaSampler = null;
				cacheDevice = device;
			}
			if (!isOwned(current)) {
				vanillaSampler = current;
			}
			if (requested <= 1 || device.getDeviceInfo().hintsAndWorkarounds().anisotropyHasKnownIssues()) {
				activeSampler = null;
				return vanilla(current);
			}
			// Compare against the borrowed sampler, never our previous override. That way a
			// stronger pack/mod setting survives, but lowering our own level still works.
			GpuSampler base = vanillaSampler != null && !isSamplerClosed(vanillaSampler) ? vanillaSampler : current;
			int existing = base == vanillaSampler ? base.getMaxAnisotropy() : 1;
			int level = effectiveLevel(existing, requested, device.getDeviceInfo().limits().maxAnisotropy());
			if (level <= existing) {
				activeSampler = null;
				return vanilla(current);
			}
			// Anisotropy only engages on a filtered, mipmapped minification path, so minify linearly
			// with full mipmap range (unclamping vanilla's non-mipmapped maxLod = 0.0) while keeping
			// magnification nearest for crisp close-up texels.
			OptionalDouble maxLod = effectiveMaxLod(base.getMaxLod());
			SamplerKey key = new SamplerKey(level, base.getAddressModeU(), base.getAddressModeV(), base.getMagFilter(), maxLod);
			GpuSampler cached = CACHE.get(key);
			if (cached == null || isSamplerClosed(cached)) {
				cached = device.createSampler(
					base.getAddressModeU(),
					base.getAddressModeV(),
					FilterMode.LINEAR,
					base.getMagFilter(),
					level,
					maxLod
				);
				CACHE.put(key, cached);
			}
			activeSampler = cached;
			return cached;
		} catch (RuntimeException e) {
			if (!failureLogged) {
				failureLogged = true;
				EphemeraClient.LOGGER.warn("Anisotropic filtering unavailable, keeping vanilla sampler: {}", e.toString());
			}
			return current;
		}
	}

	/**
	 * Anisotropy for the terrain sampler {@code LevelRenderer} creates for chunk layers: vanilla's
	 * level, raised to Ephemera's clamped level when Crisp Mipmaps is on. RGSS samples with explicit
	 * LODs (where anisotropy never engages), so it is left alone, as is any device with known
	 * anisotropy issues. Called only when vanilla (re)creates the sampler.
	 */
	public static int terrainAnisotropy(int vanillaAnisotropy, boolean vanillaRgss) {
		try {
			int requested = VisualsRuntime.anisotropy();
			if (requested <= 1 || vanillaRgss) {
				return vanillaAnisotropy;
			}
			GpuDevice device = RenderSystem.tryGetDevice();
			if (device == null || device.getDeviceInfo().hintsAndWorkarounds().anisotropyHasKnownIssues()) {
				return vanillaAnisotropy;
			}
			return effectiveLevel(vanillaAnisotropy, requested, device.getDeviceInfo().limits().maxAnisotropy());
		} catch (RuntimeException e) {
			return vanillaAnisotropy;
		}
	}

	/** The terrain sampler was made with this level. */
	public static void terrainSamplerCreated(int level) {
		GpuDevice device = RenderSystem.tryGetDevice();
		String forced = System.getProperty("ephemera.terrain.integrated");
		plainTerrain = level <= 1 && (forced != null ? Boolean.parseBoolean(forced) : device != null
			&& GlVendor.isIntelIntegrated(device.getDeviceInfo().name(), device.getDeviceInfo().vendorName()));
	}

	/** What to write for {@code UseRgss}, see {@link ShaderSourcePatcher#PLAIN_SAMPLE}. */
	public static int filterMode(int useRgss) {
		return useRgss == 0 && plainTerrain ? ShaderSourcePatcher.PLAIN_FILTERING : useRgss;
	}

	static int effectiveLevel(int existing, int requested, int limit) {
		return Math.max(existing, Math.min(requested, limit));
	}

	static OptionalDouble effectiveMaxLod(OptionalDouble baseMaxLod) {
		if (baseMaxLod == null || baseMaxLod.isEmpty() || baseMaxLod.getAsDouble() <= 0.25) {
			return OptionalDouble.empty();
		}
		return baseMaxLod;
	}

	/**
	 * True once after {@link #refreshBlockAtlas()}: makes {@code LevelRenderer} take its own
	 * sampler-reset path on the next main pass, which closes the old terrain sampler (deferred on
	 * Vulkan) and creates one with the current level. Render thread only.
	 */
	public static boolean consumeTerrainSamplerReset() {
		if (!terrainSamplerReset) {
			return false;
		}
		terrainSamplerReset = false;
		return true;
	}

	/** Re-evaluates the block atlas and terrain samplers (settings change or shader pack toggle). */
	@SuppressWarnings("deprecation") // texture location of the block atlas has no replacement constant
	public static void refreshBlockAtlas() {
		terrainSamplerReset = true;
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.getTextureManager() == null) {
			return;
		}
		AbstractTexture atlas = mc.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
		if (atlas == null || atlas.getSampler() == null) {
			return;
		}
		GpuSampler resolved = resolve(atlas.getSampler());
		if (resolved != atlas.getSampler()) {
			((AbstractTextureAccessor) atlas).ephemera$setSampler(resolved);
		}
	}

	/**
	 * Closes and drops retired GPU samplers while preserving any sampler currently bound to the
	 * live block atlas (AtlasManager uploads before ModelManager.apply triggers resource cleanup).
	 */
	@SuppressWarnings("deprecation")
	public static void clearCache() {
		if (CACHE.isEmpty()) {
			return;
		}
		GpuDevice device = RenderSystem.tryGetDevice();
		if (device != cacheDevice) {
			CACHE.clear();
			RETIRED.clear();
			activeSampler = null;
			vanillaSampler = null;
			cacheDevice = device;
			return;
		}
		GpuSampler live = activeSampler;
		try {
			Minecraft mc = Minecraft.getInstance();
			if (mc != null && mc.getTextureManager() != null) {
				AbstractTexture atlas = mc.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
				if (atlas != null && atlas.getSampler() != null) {
					live = atlas.getSampler();
				}
			}
		} catch (Throwable ignored) {}

		var it = CACHE.entrySet().iterator();
		while (it.hasNext()) {
			GpuSampler sampler = it.next().getValue();
			if (sampler == live || sampler == activeSampler) {
				continue;
			}
			it.remove();
			try {
				if (!isSamplerClosed(sampler)) {
					sampler.close();
				}
			} catch (Throwable ignored) {}
			if (RETIRED.size() >= MAX_RETIRED) {
				RETIRED.clear();
			}
			RETIRED.add(sampler);
		}
	}

	private static boolean isOwned(GpuSampler sampler) {
		return RETIRED.contains(sampler) || CACHE.containsValue(sampler);
	}

	/** Backend-agnostic closed check: GL and Vulkan samplers can both be closed underneath us. */
	private static boolean isSamplerClosed(GpuSampler sampler) {
		if (sampler == null || RETIRED.contains(sampler)) {
			return true;
		}
		if (sampler instanceof GlSampler gl) {
			return gl.isClosed();
		}
		MethodHandle probe = CLOSED_PROBE.get(sampler.getClass());
		if (probe == null) {
			return false;
		}
		try {
			return (boolean) probe.invoke(sampler);
		} catch (Throwable t) {
			return false;
		}
	}

	private static MethodHandle closedProbe(Class<?> type) {
		try {
			return MethodHandles.publicLookup().findVirtual(type, "isClosed", MethodType.methodType(boolean.class));
		} catch (ReflectiveOperationException ignored) {
		}
		for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
			try {
				Field field = c.getDeclaredField("closed");
				if (field.getType() == boolean.class) {
					field.setAccessible(true);
					return MethodHandles.lookup().unreflectGetter(field);
				}
			} catch (ReflectiveOperationException | RuntimeException ignored) {
			}
		}
		return null;
	}

	/**
	 * Device teardown: closes every sampler this service created on {@code closing} and clears
	 * all cached state, so nothing outlives the device. The borrowed {@code vanillaSampler} is
	 * never closed here — vanilla (or another mod) owns it. A no-op when the closing device is
	 * not the one currently cached. Called from {@code VulkanDevicePipelineCacheSaveMixin} while
	 * the device is still alive.
	 */
	public static void onDeviceClose(GpuDevice closing) {
		if (closing == null || closing != cacheDevice) {
			return;
		}
		for (GpuSampler sampler : CACHE.values()) {
			try {
				if (!isSamplerClosed(sampler)) {
					sampler.close();
				}
			} catch (Throwable ignored) {}
		}
		CACHE.clear();
		RETIRED.clear();
		activeSampler = null;
		vanillaSampler = null;
		cacheDevice = null;
	}

	/** Vanilla's last atlas sampler, falling back to the incoming one, then vanilla's upload default. */
	private static GpuSampler vanilla(GpuSampler current) {
		if (vanillaSampler != null && !isSamplerClosed(vanillaSampler)) {
			return vanillaSampler;
		}
		if (!isOwned(current) && !isSamplerClosed(current)) {
			return current;
		}
		return RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
	}
}
