package com.ephemera.render.backend;

import com.ephemera.mixin.ClientMixinIntrospection;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * Small render-thread-only pool of empty {@link ArrayList}s for
 * {@code FeatureRenderDispatcher$PreparedFrame}'s per-phase and per-feature group lists.
 *
 * <p>One {@code PreparedFrame} serves the world, GUI and picture-in-picture passes in turn, and its
 * {@code close()} drops every list that stayed empty for a whole pass. A list used by only one pass
 * is therefore dropped by the next pass and regrown from capacity 0 by
 * {@code PhaseSubmitGrouper} every frame (JFR: ~48.5 MB / 10 s of {@code ArrayList.grow} on both
 * MC 26.2 and 26.3). Dropped lists are parked here instead and handed back to the grouper.
 *
 * <p>Only plain {@code ArrayList}s are parked, always cleared, and never more than
 * {@link #MAX_POOLED}. A list that held more than {@link #MAX_RETAINED_SIZE} elements is trimmed
 * when cleared and is never parked, so one huge frame cannot pin its backing array. Calls from
 * any other thread fall back to plain allocation and dropping.
 */
public final class RenderThreadListPool {
	static final int MAX_POOLED = 128;
	static final int MAX_RETAINED_SIZE = 4096;

	private static final ArrayList<?>[] POOL = new ArrayList<?>[MAX_POOLED];
	private static int count;
	private static volatile Thread renderThread;
	private static int featureGroupGate = -1; // -1 = unknown, 1 = allowed, 0 = foreign mixins
	/** Shared zero-allocation {@code Map.forEach} action for clearing non-empty feature-group lists. */
	public static final BiConsumer<Object, List<?>> CLEAR_FOR_REUSE_ENTRY = (k, list) -> clearForReuse(list);

	private RenderThreadListPool() {}

	private static boolean onRenderThread() {
		Thread cur = Thread.currentThread();
		if (cur == renderThread) {
			return true;
		}
		if (renderThread == null && RenderSystem.isOnRenderThread()) {
			renderThread = cur;
			return true;
		}
		return false;
	}

	/** An empty list: a parked one on the render thread when available, otherwise a new one. */
	@SuppressWarnings("unchecked")
	public static <T> ArrayList<T> borrow() {
		if (count > 0 && onRenderThread()) {
			ArrayList<T> list = (ArrayList<T>) POOL[--count];
			POOL[count] = null;
			return list;
		}
		return new ArrayList<>();
	}

	/**
	 * Clears {@code list} and parks it for {@link #borrow()} if it is a plain {@code ArrayList} of
	 * bounded size, the pool has room and this is the render thread. Returns whether it was parked.
	 * The caller must no longer use the list either way.
	 */
	public static boolean recycle(List<?> list) {
		if (list == null || list.getClass() != ArrayList.class || !onRenderThread()) {
			return false;
		}
		boolean retain = list.size() <= MAX_RETAINED_SIZE && count < MAX_POOLED;
		list.clear();
		if (retain) {
			POOL[count++] = (ArrayList<?>) list;
		}
		return retain;
	}

	/**
	 * Clears a list that stays in use, trimming its backing array if it grew past
	 * {@link #MAX_RETAINED_SIZE} so a later {@link #recycle} never parks an oversized array.
	 * Returns whether it was trimmed.
	 */
	public static boolean clearForReuse(List<?> list) {
		boolean oversized = list.size() > MAX_RETAINED_SIZE;
		list.clear();
		if (oversized && list instanceof ArrayList<?> array) {
			array.trimToSize();
			return true;
		}
		return false;
	}

	/**
	 * Whether the feature-group list hooks may pool: false once a non-Ephemera mixin is found on
	 * {@code PreparedFrame} or {@code PhaseSubmitGrouper}. Both hooks share this gate so a list is
	 * never borrowed without the matching recycle path, or the reverse.
	 */
	public static boolean featureGroupPoolingAllowed() {
		int gate = featureGroupGate;
		if (gate < 0) {
			gate = hasForeignMixins("net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PreparedFrame")
				|| hasForeignMixins("net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PhaseSubmitGrouper") ? 0 : 1;
			featureGroupGate = gate;
		}
		return gate == 1;
	}

	private static boolean hasForeignMixins(String className) {
		try {
			return ClientMixinIntrospection.hasForeignMixins(Class.forName(className, false, RenderThreadListPool.class.getClassLoader()));
		} catch (Throwable t) {
			return true;
		}
	}

	static int pooledCount() {
		return count;
	}

	/** Test hook: binds the owning thread without touching {@code RenderSystem}. */
	static void bindRenderThread(Thread thread) {
		renderThread = thread;
	}

	/** Test hook: forces the foreign-mixin gate (-1 unknown, 0 closed, 1 open). */
	static void setFeatureGroupGate(int gate) {
		featureGroupGate = gate;
	}

	/** Test hook: empties the pool. */
	static void reset() {
		Arrays.fill(POOL, null);
		count = 0;
	}
}
