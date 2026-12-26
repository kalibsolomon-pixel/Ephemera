package com.ephemera.render.instancing;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import net.minecraft.client.model.geom.ModelPart;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/**
 * Baked model geometry keyed on {@code Model.root()} identity, plus the CPU copy of the shared
 * vertex arena every instanced draw reads. Roots that cannot be baked are remembered so they are
 * not retried. The arena only grows between reloads, so a {@code baseVertex} handed out earlier in a
 * frame stays valid; a mutated tree is only unmapped and rebaked under a new key on its next use.
 * A resource reload or world change clears everything. Render thread only.
 */
public final class ModelGeometryCache {
	/** Distinct models kept at once; later ones keep the CPU path until the next reload. */
	static final int MAX_MODELS = 512;
	/** Arena size cap in vertices, so the RG16 part indices and baseVertex stay small. */
	static final int MAX_ARENA_VERTICES = 1 << 20;

	private static final Object UNBAKEABLE = new Object();
	private static final IdentityHashMap<ModelPart, Object> GEOMETRY = new IdentityHashMap<>();
	private static final ArrayList<Runnable> CLEAR_HOOKS = new ArrayList<>(2);
	private static long arena;
	private static int arenaCapacity;
	private static int arenaVertices;
	private static long epoch = 1L;
	private static long contentVersion = 1L;
	private static boolean clearPending;
	private static int stale;

	private ModelGeometryCache() {}

	/** Geometry for {@code root}, baking it into the arena on first use, or {@code null}. */
	public static @Nullable ModelGeometry geometry(ModelPart root) {
		Object cached = GEOMETRY.get(root);
		if (cached instanceof ModelGeometry geometry) {
			return geometry;
		}
		if (cached != null || GEOMETRY.size() >= MAX_MODELS) {
			return null;
		}
		ModelGeometry geometry = ModelGeometry.bake(root);
		if (geometry == null || arenaVertices + geometry.vertexCount > MAX_ARENA_VERTICES) {
			GEOMETRY.put(root, UNBAKEABLE);
			return null;
		}
		append(geometry);
		GEOMETRY.put(root, geometry);
		return geometry;
	}

	/** Registers a callback invoked during {@link #applyPendingClear()} (e.g. item geometry cache). */
	public static void registerClearHook(Runnable hook) {
		if (hook != null && !CLEAR_HOOKS.contains(hook)) {
			CLEAR_HOOKS.add(hook);
		}
	}

	/**
	 * Appends pre-baked little-endian {@link ModelGeometry#VERTEX_BYTES}-stride vertices into the
	 * shared arena, returning the assigned {@code baseVertex}, or {@code -1} if arena capacity is full.
	 */
	public static int appendExternal(ByteBuffer vertices, int vertexCount) {
		if (vertexCount <= 0 || arenaVertices + vertexCount > MAX_ARENA_VERTICES) {
			return -1;
		}
		int bytes = vertexCount * ModelGeometry.VERTEX_BYTES;
		int used = arenaVertices * ModelGeometry.VERTEX_BYTES;
		if (used + bytes > arenaCapacity) {
			int capacity = Math.max(64 * 1024, Integer.highestOneBit(used + bytes - 1) << 1);
			long next = arena == 0L ? MemoryUtil.nmemAlloc(capacity) : MemoryUtil.nmemRealloc(arena, capacity);
			if (next == 0L) {
				throw new OutOfMemoryError("Ephemera instanced model arena");
			}
			arena = next;
			arenaCapacity = capacity;
		}
		MemoryUtil.memByteBuffer(arena + used, bytes).put(vertices.duplicate());
		int baseVertex = arenaVertices;
		arenaVertices += vertexCount;
		contentVersion++;
		return baseVertex;
	}

	private static void append(ModelGeometry geometry) {
		int bytes = geometry.vertexCount * ModelGeometry.VERTEX_BYTES;
		int used = arenaVertices * ModelGeometry.VERTEX_BYTES;
		if (used + bytes > arenaCapacity) {
			int capacity = Math.max(64 * 1024, Integer.highestOneBit(used + bytes - 1) << 1);
			long next = arena == 0L ? MemoryUtil.nmemAlloc(capacity) : MemoryUtil.nmemRealloc(arena, capacity);
			if (next == 0L) {
				throw new OutOfMemoryError("Ephemera instanced model arena");
			}
			arena = next;
			arenaCapacity = capacity;
		}
		MemoryUtil.memByteBuffer(arena + used, bytes).put(geometry.vertices.duplicate());
		geometry.baseVertex = arenaVertices;
		arenaVertices += geometry.vertexCount;
		contentVersion++;
	}

	/**
	 * Forgets a geometry whose tree changed after baking. Its arena range stays allocated until the
	 * next {@link #clear}, because draws recorded earlier this frame may still read it.
	 */
	public static void invalidate(ModelPart root) {
		GEOMETRY.remove(root);
	}

	/**
	 * Clears everything on the next {@link #applyPendingClear}, for resource reloads and world
	 * changes. Deferred so a reload between prepare and execute cannot move recorded geometry.
	 */
	public static void requestClear() {
		clearPending = true;
		stale++;
	}

	/** Changes when recorded geometry must not be drawn again. */
	static int generation() {
		return stale;
	}

	/** Called between feature-render cycles, when no recorded batch references the arena. */
	public static void applyPendingClear() {
		if (!clearPending) {
			return;
		}
		clearPending = false;
		GEOMETRY.clear();
		for (int i = 0; i < CLEAR_HOOKS.size(); i++) {
			CLEAR_HOOKS.get(i).run();
		}
		arenaVertices = 0;
		if (arena != 0L) {
			MemoryUtil.nmemFree(arena);
			arena = 0L;
			arenaCapacity = 0;
		}
		epoch++;
		contentVersion++;
	}

	/** Changes whenever the arena content changes; the GPU copy is stale until re-uploaded. */
	public static long contentVersion() {
		return contentVersion;
	}

	public static long epoch() {
		return epoch;
	}

	public static long arenaAddress() {
		return arena;
	}

	public static int arenaBytes() {
		return arenaVertices * ModelGeometry.VERTEX_BYTES;
	}

	public static int size() {
		return GEOMETRY.size();
	}
}
