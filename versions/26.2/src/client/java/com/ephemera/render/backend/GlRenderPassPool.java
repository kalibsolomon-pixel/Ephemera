package com.ephemera.render.backend;

import com.ephemera.core.render.SmallNameSet;
import com.ephemera.core.render.SmallStringMap;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.opengl.GlSampler;
import com.mojang.blaze3d.opengl.GlTextureView;
import com.mojang.blaze3d.systems.RenderSystem;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Arrays;
import java.util.HashMap;

/**
 * Render-thread-only pool for MC 26.2 {@code GlRenderPass} backing storage: node-free flat-array
 * {@link SmallStringMap} instances for {@code uniforms} and {@code samplers} (eliminating
 * {@code HashMap$Node} churn on every pass) plus a node-free array-backed {@link SmallNameSet}
 * for {@code dirtyUniforms}.
 */
public final class GlRenderPassPool {
	private static final int MAX_POOL = 4;
	private static final int MAX_POOLED_MAP_CAPACITY = 128;

	@SuppressWarnings("unchecked")
	private static final HashMap<String, GpuBufferSlice>[] UNIFORM_POOL = new HashMap[MAX_POOL];
	private static int uniformCount;

	@SuppressWarnings("unchecked")
	private static final HashMap<String, Object>[] SAMPLER_POOL = new HashMap[MAX_POOL];
	private static int samplerCount;

	private static final SmallNameSet[] DIRTY_POOL = new SmallNameSet[MAX_POOL];
	private static int dirtyCount;

	// Render-thread-only 16-slot direct-mapped identity cache for immutable
	// GlRenderPass$TextureViewAndSampler records. Cleared on world unload, resource reload, and
	// encoder init; closed views are never returned.
	private static final int TEX_CACHE_SIZE = 16;
	private static final int TEX_CACHE_MASK = TEX_CACHE_SIZE - 1;
	private static final GlTextureView[] TEX_CACHE_VIEWS = new GlTextureView[TEX_CACHE_SIZE];
	private static final GlSampler[] TEX_CACHE_SAMPLERS = new GlSampler[TEX_CACHE_SIZE];
	private static final Object[] TEX_CACHE_BINDINGS = new Object[TEX_CACHE_SIZE];

	private static final MethodHandle TEXTURE_BINDING_CTOR = resolveTextureBindingCtor();

	private GlRenderPassPool() {}

	private static MethodHandle resolveTextureBindingCtor() {
		try {
			Class<?> cls = Class.forName("com.mojang.blaze3d.opengl.GlRenderPass$TextureViewAndSampler");
			MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(cls, MethodHandles.lookup());
			MethodHandle ctor = lookup.findConstructor(
				cls,
				MethodType.methodType(void.class, GlTextureView.class, GlSampler.class)
			);
			return ctor.asType(MethodType.methodType(Object.class, GlTextureView.class, GlSampler.class));
		} catch (ReflectiveOperationException e) {
			throw new ExceptionInInitializerError(e);
		}
	}

	private static Object allocateTextureBinding(GlTextureView view, GlSampler sampler) {
		try {
			return TEXTURE_BINDING_CTOR.invokeExact(view, sampler);
		} catch (RuntimeException | Error e) {
			throw e;
		} catch (Throwable t) {
			throw new AssertionError(t);
		}
	}

	public static Object createTextureBinding(GlTextureView view, GlSampler sampler) {
		if (view == null || sampler == null || !RenderSystem.isOnRenderThread()
			|| view.isClosed() || sampler.isClosed()) {
			return allocateTextureBinding(view, sampler);
		}
		int h = System.identityHashCode(view) * 31 ^ System.identityHashCode(sampler);
		int slot = (h ^ (h >>> 16)) & TEX_CACHE_MASK;
		if (TEX_CACHE_VIEWS[slot] == view && TEX_CACHE_SAMPLERS[slot] == sampler) {
			Object cached = TEX_CACHE_BINDINGS[slot];
			if (cached != null) {
				return cached;
			}
		}
		Object created = allocateTextureBinding(view, sampler);
		TEX_CACHE_VIEWS[slot] = view;
		TEX_CACHE_SAMPLERS[slot] = sampler;
		TEX_CACHE_BINDINGS[slot] = created;
		return created;
	}

	/** Drops cached texture-binding records so closed textures are never retained across reloads/unloads. */
	public static void clearTextureCache() {
		if (!RenderSystem.isOnRenderThread()) {
			return;
		}
		Arrays.fill(TEX_CACHE_VIEWS, null);
		Arrays.fill(TEX_CACHE_SAMPLERS, null);
		Arrays.fill(TEX_CACHE_BINDINGS, null);
	}

	public interface Releasable {
		void ephemera$releasePassStorage();
	}

	public static HashMap<String, GpuBufferSlice> acquireUniformMap() {
		if (uniformCount > 0) {
			HashMap<String, GpuBufferSlice> map = UNIFORM_POOL[--uniformCount];
			UNIFORM_POOL[uniformCount] = null;
			return map;
		}
		return new SmallStringMap<>(32);
	}

	public static void releaseUniformMap(HashMap<String, GpuBufferSlice> map) {
		if (map == null) {
			return;
		}
		map.clear();
		if (uniformCount < MAX_POOL && map instanceof SmallStringMap<?> small
			&& small.capacity() <= MAX_POOLED_MAP_CAPACITY) {
			UNIFORM_POOL[uniformCount++] = map;
		}
	}

	public static HashMap<String, Object> acquireSamplerMap() {
		if (samplerCount > 0) {
			HashMap<String, Object> map = SAMPLER_POOL[--samplerCount];
			SAMPLER_POOL[samplerCount] = null;
			return map;
		}
		return new SmallStringMap<>(16);
	}

	@SuppressWarnings("unchecked")
	public static void releaseSamplerMap(HashMap<String, ?> map) {
		if (map == null) {
			return;
		}
		map.clear();
		if (samplerCount < MAX_POOL && map instanceof SmallStringMap<?> small
			&& small.capacity() <= MAX_POOLED_MAP_CAPACITY) {
			SAMPLER_POOL[samplerCount++] = (HashMap<String, Object>) map;
		}
	}

	public static SmallNameSet acquireDirtySet() {
		if (dirtyCount > 0) {
			SmallNameSet set = DIRTY_POOL[--dirtyCount];
			DIRTY_POOL[dirtyCount] = null;
			return set;
		}
		return new SmallNameSet(24);
	}

	public static void releaseDirtySet(SmallNameSet set) {
		if (set == null) {
			return;
		}
		set.clear();
		if (dirtyCount < MAX_POOL) {
			DIRTY_POOL[dirtyCount++] = set;
		}
	}
}
