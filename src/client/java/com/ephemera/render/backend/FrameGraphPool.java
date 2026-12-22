package com.ephemera.render.backend;

import com.mojang.blaze3d.systems.RenderSystem;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;

/**
 * Bounded render-thread pool of {@link BitSet}s and plain {@link ArrayList}s for
 * {@code FrameGraphBuilder} and {@code FrameGraphBuilder$Pass} (~3–4 MB / 6 s saved on both
 * MC 26.2 and MC 26.3). Every returned collection is cleared before parking and only plain
 * instances of bounded size are kept.
 */
public final class FrameGraphPool {
	public interface ReleasablePass {
		void ephemera$recyclePassCollections();
	}

	public interface ReleasableHandle {
		ReleasableHandle ephemera$nextAliasedHandle();

		void ephemera$recycleHandleBitSet();
	}

	public interface ResourceHandleRoot {
		ReleasableHandle ephemera$initialHandle();
	}

	static final int MAX_POOLED_BITSETS = 128;
	static final int MAX_POOLED_LISTS = 128;
	static final int MAX_LIST_RETAIN_SIZE = 256;

	private static final BitSet[] BITSETS = new BitSet[MAX_POOLED_BITSETS];
	private static int bitSetCount;

	private static final ArrayList<?>[] LISTS = new ArrayList<?>[MAX_POOLED_LISTS];
	private static int listCount;

	private static volatile Thread renderThread;

	private FrameGraphPool() {}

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

	public static BitSet borrowBitSet() {
		if (bitSetCount > 0 && isRenderThread()) {
			BitSet bs = BITSETS[--bitSetCount];
			BITSETS[bitSetCount] = null;
			return bs;
		}
		return new BitSet();
	}

	public static BitSet borrowBitSet(int nbits) {
		if (bitSetCount > 0 && isRenderThread()) {
			BitSet bs = BITSETS[--bitSetCount];
			BITSETS[bitSetCount] = null;
			return bs;
		}
		return new BitSet(nbits);
	}

	public static void recycleBitSet(BitSet bs) {
		if (bs == null || bs.getClass() != BitSet.class || !isRenderThread()) {
			return;
		}
		bs.clear();
		if (bitSetCount < MAX_POOLED_BITSETS && bs.size() <= 1024) {
			BITSETS[bitSetCount++] = bs;
		}
	}

	@SuppressWarnings("unchecked")
	public static <T> ArrayList<T> borrowList() {
		if (listCount > 0 && isRenderThread()) {
			ArrayList<T> list = (ArrayList<T>) LISTS[--listCount];
			LISTS[listCount] = null;
			return list;
		}
		return new ArrayList<>(4);
	}

	public static void recycleList(List<?> list) {
		if (list == null || list.getClass() != ArrayList.class || !isRenderThread()) {
			return;
		}
		boolean retain = list.size() <= MAX_LIST_RETAIN_SIZE && listCount < MAX_POOLED_LISTS;
		list.clear();
		if (retain) {
			LISTS[listCount++] = (ArrayList<?>) list;
		}
	}

	static int pooledBitSetCount() {
		return bitSetCount;
	}

	static int pooledListCount() {
		return listCount;
	}

	static void bindRenderThreadForTest(Thread t) {
		renderThread = t;
	}

	static void resetForTest() {
		Arrays.fill(BITSETS, null);
		bitSetCount = 0;
		Arrays.fill(LISTS, null);
		listCount = 0;
	}
}
