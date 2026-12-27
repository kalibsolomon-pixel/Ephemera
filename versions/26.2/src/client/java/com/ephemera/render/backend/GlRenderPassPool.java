package com.ephemera.render.backend;

import com.ephemera.core.render.SmallNameSet;
import com.ephemera.core.render.SmallStringMap;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.opengl.GlSampler;
import com.mojang.blaze3d.opengl.GlTextureView;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.ScissorState;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Arrays;
import java.util.HashMap;

/**
 * Render-thread-only pool for MC 26.2 {@code GlRenderPass} backing storage: node-free flat-array
 * {@link SmallStringMap} instances for {@code uniforms} and {@code samplers} (eliminating
 * {@code HashMap$Node} churn on every pass) plus a node-free array-backed {@link SmallNameSet}
 * for {@code dirtyUniforms}, pooled 16-slot {@code vertexBuffers} arrays and per-pass
 * {@code ScissorState}s, and a set-associative
 * cache of the immutable {@code TextureViewAndSampler} records that every {@code bindTexture}
 * would otherwise allocate.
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

	private static final GpuBufferSlice[][] VERTEX_BUFFER_POOL = new GpuBufferSlice[MAX_POOL][];
	private static int vertexBufferCount;

	private static final ScissorState[] SCISSOR_POOL = new ScissorState[MAX_POOL];
	private static int scissorCount;

	// Render-thread-only identity cache for immutable GlRenderPass$TextureViewAndSampler records:
	// 64 sets x 4 ways, round-robin replacement, closed entries reused first. The previous 16-slot
	// direct-mapped table thrashed on frames that bind more than a handful of distinct textures
	// (entities, GUI, particles), allocating a fresh record on nearly every bind. Cleared on world
	// unload, resource reload, and encoder init; closed views are never returned.
	private static final int TEX_CACHE_WAYS = 4;
	private static final int TEX_CACHE_SETS = 64;
	private static final int TEX_CACHE_SIZE = TEX_CACHE_SETS * TEX_CACHE_WAYS;
	private static final GlTextureView[] TEX_CACHE_VIEWS = new GlTextureView[TEX_CACHE_SIZE];
	private static final GlSampler[] TEX_CACHE_SAMPLERS = new GlSampler[TEX_CACHE_SIZE];
	private static final Object[] TEX_CACHE_BINDINGS = new Object[TEX_CACHE_SIZE];
	private static final byte[] TEX_CACHE_NEXT_VICTIM = new byte[TEX_CACHE_SETS];
	private static GlTextureView lastTexView;
	private static GlSampler lastTexSampler;
	private static Object lastTexBinding;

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
		if (view == lastTexView && sampler == lastTexSampler) {
			return lastTexBinding;
		}
		int h = System.identityHashCode(view) * 0x9E3779B1 + System.identityHashCode(sampler);
		int set = (h ^ (h >>> 15)) & (TEX_CACHE_SETS - 1);
		int base = set * TEX_CACHE_WAYS;
		int free = -1;
		for (int i = base; i < base + TEX_CACHE_WAYS; i++) {
			GlTextureView cachedView = TEX_CACHE_VIEWS[i];
			if (cachedView == view && TEX_CACHE_SAMPLERS[i] == sampler) {
				Object hit = TEX_CACHE_BINDINGS[i];
				lastTexView = view;
				lastTexSampler = sampler;
				lastTexBinding = hit;
				return hit;
			}
			if (free < 0 && (cachedView == null || cachedView.isClosed() || TEX_CACHE_SAMPLERS[i].isClosed())) {
				free = i;
			}
		}
		if (free < 0) {
			int victim = TEX_CACHE_NEXT_VICTIM[set];
			TEX_CACHE_NEXT_VICTIM[set] = (byte) ((victim + 1) & (TEX_CACHE_WAYS - 1));
			free = base + victim;
		}
		Object created = allocateTextureBinding(view, sampler);
		TEX_CACHE_VIEWS[free] = view;
		TEX_CACHE_SAMPLERS[free] = sampler;
		TEX_CACHE_BINDINGS[free] = created;
		lastTexView = view;
		lastTexSampler = sampler;
		lastTexBinding = created;
		return created;
	}

	/** Drops cached texture-binding records so closed textures are never retained across reloads/unloads. */
	public static void clearTextureCache() {
		if (!RenderSystem.isOnRenderThread()) {
			return;
		}
		lastTexView = null;
		lastTexSampler = null;
		lastTexBinding = null;
		Arrays.fill(TEX_CACHE_VIEWS, null);
		Arrays.fill(TEX_CACHE_SAMPLERS, null);
		Arrays.fill(TEX_CACHE_BINDINGS, null);
		Arrays.fill(TEX_CACHE_NEXT_VICTIM, (byte) 0);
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

	public static void replayOtherNames(SmallNameSet dirty, java.util.ArrayList<String> other) {
		for (int i = 0, n = other.size(); i < n; i++) dirty.add(other.get(i));
	}

	public static SmallNameSet acquireDirtySet() {
		if (dirtyCount > 0) {
			SmallNameSet set = DIRTY_POOL[--dirtyCount];
			DIRTY_POOL[dirtyCount] = null;
			return set;
		}
		return new SmallNameSet(24);
	}

	/**
	 * A cleared {@code GlRenderPass.vertexBuffers} array of {@code length} slots. Render thread
	 * only; the pass must hand it back through {@link #releaseVertexBuffers} once closed and never
	 * touch it again.
	 */
	public static GpuBufferSlice[] acquireVertexBuffers(int length) {
		if (vertexBufferCount > 0 && VERTEX_BUFFER_POOL[vertexBufferCount - 1].length == length) {
			GpuBufferSlice[] buffers = VERTEX_BUFFER_POOL[--vertexBufferCount];
			VERTEX_BUFFER_POOL[vertexBufferCount] = null;
			return buffers;
		}
		return new GpuBufferSlice[length];
	}

	public static void releaseVertexBuffers(GpuBufferSlice[] buffers) {
		if (buffers == null) {
			return;
		}
		Arrays.fill(buffers, null);
		if (vertexBufferCount < MAX_POOL) {
			VERTEX_BUFFER_POOL[vertexBufferCount++] = buffers;
		}
	}

	/**
	 * A {@code GlRenderPass.scissorState} instance. Render thread only; the pass constructor
	 * overwrites every field via {@code setFrom(defaultScissorState)} right after allocation, and
	 * the pass hands it back through {@link #releaseScissorState} once closed.
	 */
	public static ScissorState acquireScissorState() {
		if (scissorCount > 0) {
			ScissorState state = SCISSOR_POOL[--scissorCount];
			SCISSOR_POOL[scissorCount] = null;
			return state;
		}
		return new ScissorState();
	}

	public static void releaseScissorState(ScissorState state) {
		if (state == null) {
			return;
		}
		state.disable();
		if (scissorCount < MAX_POOL) {
			SCISSOR_POOL[scissorCount++] = state;
		}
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
