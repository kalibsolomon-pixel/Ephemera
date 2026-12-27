package com.ephemera.render.culling;

import com.mojang.blaze3d.systems.RenderSystem;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.renderer.entity.state.EntityRenderState;

/**
 * Render-thread-only bounded pool of plain {@link ArrayList}s backing
 * {@link EntityRenderState#shadowPieces}. Eliminates per-entity per-frame {@code ArrayList} and
 * {@code ArrayList.grow} ({@code Object[10]}) churn inside {@link FastShadowCache} (~8.4 MB / 6 s
 * in {@code dense_world_crowd}) while guaranteeing zero aliasing by detaching each recycled state's
 * field to {@code List.of()} when {@code LevelRenderState.reset()} clears the frame's states.
 */
public final class ShadowPiecesListPool {
	public interface Releasable {
		void ephemera$releaseShadowPieces();
	}

	// Dense worlds (e.g., dense_world_crowd / large PvP arenas) render 700-1500 entities per frame;
	// 2048 pooled ShadowPieceLists retain <= 2 MiB (trimmed at <= MAX_RETAINED_SIZE pieces each)
	// while avoiding per-entity ArrayList/ShadowPiece churn every frame.
	static final int MAX_POOLED = 2048;
	static final int MAX_RETAINED_SIZE = 64;

	@SuppressWarnings("unchecked")
	private static final ArrayList<EntityRenderState.ShadowPiece>[] POOL = new ArrayList[MAX_POOLED];
	private static int count;
	private static final Releasable[] STAGED = new Releasable[MAX_POOLED];
	private static int stagedCount;
	private static volatile Thread renderThread;

	private ShadowPiecesListPool() {}

	public static boolean isRenderThread() {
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

	public static ArrayList<EntityRenderState.ShadowPiece> borrow() {
		if (count > 0 && isRenderThread()) {
			ArrayList<EntityRenderState.ShadowPiece> list = POOL[--count];
			POOL[count] = null;
			return list;
		}
		return new ShadowPieceList();
	}

	/**
	 * Records extracted entity render states right before {@code LevelRenderer.submitFeatures}
	 * clears {@code LevelRenderState.entityRenderStates}. Their {@code shadowPieces} lists stay
	 * live through {@code FeatureRenderDispatcher.prepareFrame} and are recycled on the next
	 * {@link #releaseStaged()} at {@code LevelRenderState.reset()}.
	 */
	public static void stageForRelease(List<EntityRenderState> states) {
		int n = states.size();
		if (n == 0 || !isRenderThread()) {
			return;
		}
		int remaining = MAX_POOLED - stagedCount;
		if (remaining <= 0) {
			return;
		}
		int take = Math.min(n, remaining);
		for (int i = 0; i < take; i++) {
			if (states.get(i) instanceof Releasable releasable) {
				STAGED[stagedCount++] = releasable;
			}
		}
	}

	/** Stages a single non-RenderStatePool entity state for shadow-list recycling on next reset. */
	public static void stageOne(Releasable releasable) {
		if (releasable != null && stagedCount < MAX_POOLED && isRenderThread()) {
			STAGED[stagedCount++] = releasable;
		}
	}

	/**
	 * Detaches and recycles all previously staged entity render states once the frame's shadow
	 * feature rendering has completed.
	 */
	public static void releaseStaged() {
		int n = stagedCount;
		if (n == 0 || !isRenderThread()) {
			return;
		}
		stagedCount = 0;
		for (int i = 0; i < n; i++) {
			Releasable r = STAGED[i];
			STAGED[i] = null;
			if (r != null) {
				r.ephemera$releaseShadowPieces();
			}
		}
	}

	public static boolean recycle(List<EntityRenderState.ShadowPiece> list) {
		if (list == null || !isRenderThread()) {
			return false;
		}
		Class<?> cls = list.getClass();
		if (cls != ShadowPieceList.class && cls != ArrayList.class) {
			return false;
		}
		boolean retain = list.size() <= MAX_RETAINED_SIZE && count < MAX_POOLED;
		if (list instanceof ShadowPieceList fast) {
			fast.trimForPool(MAX_RETAINED_SIZE);
		} else {
			list.clear();
		}
		if (retain) {
			POOL[count++] = (ArrayList<EntityRenderState.ShadowPiece>) list;
		}
		return retain;
	}

	public static void clear() {
		if (isRenderThread()) {
			releaseStaged();
			Arrays.fill(POOL, 0, count, null);
			count = 0;
		}
	}

	static int pooledCount() {
		return count;
	}

	static int stagedCount() {
		return stagedCount;
	}

	static void bindRenderThreadForTest(Thread t) {
		renderThread = t;
	}

	static void resetForTest() {
		Arrays.fill(STAGED, null);
		stagedCount = 0;
		Arrays.fill(POOL, null);
		count = 0;
	}
}
