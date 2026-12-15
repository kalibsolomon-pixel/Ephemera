package com.ephemera.render.gui;

import com.mojang.blaze3d.systems.RenderSystem;
import java.util.Comparator;
import java.util.List;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;

/**
 * Allocation-free equivalent of vanilla's {@code GuiRenderer.ELEMENT_SORT_COMPARATOR}: scissor area
 * (top, bottom, left, right; nulls first), then pipeline sort key, then texture setup sort key
 * (nulls first). Vanilla builds this from boxed {@code Comparator.comparing} chains, which allocate
 * and unbox on every comparison of every element in every layer.
 *
 * <p>{@link #sort(List)} further avoids {@code TimSort}'s repeated megamorphic interface calls on
 * {@code GuiElementRenderState}: a single O(N) pass checks sortedness while capturing primitive
 * sort keys ({@code int pipeKey}, {@code long texOrder} with {@code Long.MIN_VALUE} for null) into
 * reusable render-thread scratch arrays. Already-sorted layers return immediately with zero writes
 * to the list; small unsorted uniform-scissor layers ({@code <= 64}) run a strictly stable
 * primitive binary insertion sort over index slots (zero GC write barriers) and apply the resulting
 * permutation in-place via cycle decomposition, touching only elements that actually moved.
 */
public final class GuiElementOrder implements Comparator<GuiElementRenderState> {
	public static final GuiElementOrder INSTANCE = new GuiElementOrder();

	private static final int FAST_KEY_SORT_MAX = 64;
	private static final int[] SCRATCH_PIPE_KEYS = new int[FAST_KEY_SORT_MAX];
	private static final long[] SCRATCH_TEX_ORDER = new long[FAST_KEY_SORT_MAX];
	private static final int[] SCRATCH_ORDER = new int[FAST_KEY_SORT_MAX];
	private static boolean scratchInUse;
	private static volatile Thread cachedRenderThread;

	private GuiElementOrder() {}

	@Override
	public int compare(GuiElementRenderState a, GuiElementRenderState b) {
		int scCmp = compareScissors(a.scissorArea(), b.scissorArea());
		if (scCmp != 0) {
			return scCmp;
		}
		var pipelineA = a.pipeline();
		var pipelineB = b.pipeline();
		if (pipelineA != pipelineB) {
			int result = Integer.compare(pipelineA.getSortKey(), pipelineB.getSortKey());
			if (result != 0) {
				return result;
			}
		}
		TextureSetup textureA = a.textureSetup();
		TextureSetup textureB = b.textureSetup();
		if (textureA == textureB) {
			return 0;
		}
		if (textureA == null) {
			return -1;
		}
		if (textureB == null) {
			return 1;
		}
		return Integer.compare(textureA.getSortKey(), textureB.getSortKey());
	}

	private static int compareScissors(ScreenRectangle scissorA, ScreenRectangle scissorB) {
		if (scissorA == scissorB) {
			return 0;
		}
		if (scissorA == null) {
			return -1;
		}
		if (scissorB == null) {
			return 1;
		}
		int result = Integer.compare(scissorA.top(), scissorB.top());
		if (result != 0) {
			return result;
		}
		result = Integer.compare(scissorA.bottom(), scissorB.bottom());
		if (result != 0) {
			return result;
		}
		result = Integer.compare(scissorA.left(), scissorB.left());
		if (result != 0) {
			return result;
		}
		return Integer.compare(scissorA.right(), scissorB.right());
	}

	/**
	 * Strictly stable sort matching {@code list.sort(INSTANCE)} bit-for-bit while minimizing
	 * megamorphic {@code GuiElementRenderState} interface dispatches and GC write barriers.
	 */
	public static void sort(List<GuiElementRenderState> list) {
		int n = list.size();
		if (n <= 1) {
			return;
		}
		if (n == 2) {
			GuiElementRenderState a = list.get(0);
			GuiElementRenderState b = list.get(1);
			if (INSTANCE.compare(a, b) > 0) {
				list.set(0, b);
				list.set(1, a);
			}
			return;
		}
		if (n <= FAST_KEY_SORT_MAX && isOnRenderThreadSafe() && !scratchInUse) {
			scratchInUse = true;
			try {
				if (sortSmallSinglePass(list, n, SCRATCH_PIPE_KEYS, SCRATCH_TEX_ORDER, SCRATCH_ORDER)) {
					return;
				}
			} finally {
				scratchInUse = false;
			}
			list.sort(INSTANCE);
			return;
		}
		if (isAlreadySorted(list, n)) {
			return;
		}
		list.sort(INSTANCE);
	}

	private static boolean isAlreadySorted(List<GuiElementRenderState> list, int n) {
		GuiElementRenderState e0 = list.get(0);
		ScreenRectangle prevScissor = e0.scissorArea();
		var prevPipe = e0.pipeline();
		TextureSetup prevTex = e0.textureSetup();
		int prevPipeKey = prevPipe.getSortKey();
		long prevTexOrder = prevTex == null ? Long.MIN_VALUE : (long) prevTex.getSortKey();
		for (int i = 1; i < n; i++) {
			GuiElementRenderState cur = list.get(i);
			ScreenRectangle sc = cur.scissorArea();
			var pl = cur.pipeline();
			TextureSetup tx = cur.textureSetup();
			if (sc == prevScissor && pl == prevPipe && tx == prevTex) {
				continue;
			}
			int cmp = compareScissors(prevScissor, sc);
			int curPipeKey = pl == prevPipe ? prevPipeKey : pl.getSortKey();
			long curTexOrder = tx == prevTex ? prevTexOrder : (tx == null ? Long.MIN_VALUE : (long) tx.getSortKey());
			if (cmp == 0) {
				if (prevPipeKey != curPipeKey) {
					cmp = prevPipeKey < curPipeKey ? -1 : 1;
				} else if (prevTexOrder != curTexOrder) {
					cmp = prevTexOrder < curTexOrder ? -1 : 1;
				}
			}
			if (cmp > 0) {
				return false;
			}
			prevScissor = sc;
			prevPipe = pl;
			prevPipeKey = curPipeKey;
			prevTex = tx;
			prevTexOrder = curTexOrder;
		}
		return true;
	}

	private static boolean isOnRenderThreadSafe() {
		Thread cur = Thread.currentThread();
		if (cur == cachedRenderThread) {
			return true;
		}
		try {
			if (RenderSystem.isOnRenderThread()) {
				cachedRenderThread = cur;
				return true;
			}
		} catch (Throwable ignored) {
			// Unit tests without RenderSystem initialized.
		}
		return false;
	}

	/**
	 * Single-pass sortedness check + primitive-key stable sort for {@code n <= 64}. Returns
	 * {@code true} if the list is now sorted (either already sorted or sorted in-place), or
	 * {@code false} if elements have mixed scissor areas and need the general fallback sort.
	 */
	static boolean sortSmallSinglePass(
		List<GuiElementRenderState> list,
		int n,
		int[] pipeKeys,
		long[] texOrder,
		int[] order
	) {
		if (n <= 1) {
			return true;
		}
		GuiElementRenderState e0 = list.get(0);
		ScreenRectangle firstScissor = e0.scissorArea();
		ScreenRectangle prevScissor = firstScissor;
		var prevPipe = e0.pipeline();
		TextureSetup prevTex = e0.textureSetup();
		int prevPipeKey = prevPipe.getSortKey();
		long prevTexOrder = prevTex == null ? Long.MIN_VALUE : (long) prevTex.getSortKey();
		pipeKeys[0] = prevPipeKey;
		texOrder[0] = prevTexOrder;
		boolean allSameScissor = true;
		int firstUnsorted = -1;

		for (int i = 1; i < n; i++) {
			GuiElementRenderState cur = list.get(i);
			ScreenRectangle sc = cur.scissorArea();
			var pl = cur.pipeline();
			TextureSetup tx = cur.textureSetup();
			if (sc == prevScissor && pl == prevPipe && tx == prevTex) {
				if (allSameScissor) {
					pipeKeys[i] = prevPipeKey;
					texOrder[i] = prevTexOrder;
				}
				continue;
			}
			int curPipeKey = pl == prevPipe ? prevPipeKey : pl.getSortKey();
			long curTexOrder = tx == prevTex ? prevTexOrder : (tx == null ? Long.MIN_VALUE : (long) tx.getSortKey());
			if (sc == firstScissor && allSameScissor) {
				pipeKeys[i] = curPipeKey;
				texOrder[i] = curTexOrder;
				if (prevPipeKey > curPipeKey || (prevPipeKey == curPipeKey && prevTexOrder > curTexOrder)) {
					firstUnsorted = i;
					break;
				}
			} else {
				allSameScissor = false;
				int cmp = compareScissors(prevScissor, sc);
				if (cmp == 0) {
					if (prevPipeKey != curPipeKey) {
						cmp = prevPipeKey < curPipeKey ? -1 : 1;
					} else if (prevTexOrder != curTexOrder) {
						cmp = prevTexOrder < curTexOrder ? -1 : 1;
					}
				}
				if (cmp > 0) {
					return false;
				}
			}
			prevScissor = sc;
			prevPipe = pl;
			prevPipeKey = curPipeKey;
			prevTex = tx;
			prevTexOrder = curTexOrder;
		}
		if (firstUnsorted < 0) {
			return true;
		}

		// Finish extracting remaining keys [firstUnsorted + 1 .. n - 1] in one pass (verifying uniform scissor).
		var cachedPipe = prevPipe;
		int cachedPipeKey = prevPipeKey;
		TextureSetup cachedTex = prevTex;
		long cachedTexOrder = prevTexOrder;
		for (int i = firstUnsorted + 1; i < n; i++) {
			GuiElementRenderState cur = list.get(i);
			if (cur.scissorArea() != firstScissor) {
				return false;
			}
			var pl = cur.pipeline();
			if (pl != cachedPipe) {
				cachedPipe = pl;
				cachedPipeKey = pl.getSortKey();
			}
			pipeKeys[i] = cachedPipeKey;
			TextureSetup tx = cur.textureSetup();
			if (tx != cachedTex) {
				cachedTex = tx;
				cachedTexOrder = tx == null ? Long.MIN_VALUE : (long) tx.getSortKey();
			}
			texOrder[i] = cachedTexOrder;
		}

		for (int i = 0; i < n; i++) {
			order[i] = i;
		}

		// Strictly stable binary insertion sort over primitive arrays starting at firstUnsorted (zero GC barriers).
		for (int i = firstUnsorted; i < n; i++) {
			int pk = pipeKeys[i];
			long to = texOrder[i];
			int prevPk = pipeKeys[i - 1];
			if (prevPk < pk || (prevPk == pk && texOrder[i - 1] <= to)) {
				continue;
			}
			int lo = 0;
			int hi = i;
			while (lo < hi) {
				int mid = (lo + hi) >>> 1;
				int mpk = pipeKeys[mid];
				if (mpk < pk || (mpk == pk && texOrder[mid] <= to)) {
					lo = mid + 1;
				} else {
					hi = mid;
				}
			}
			int ord = order[i];
			for (int j = i; j > lo; j--) {
				pipeKeys[j] = pipeKeys[j - 1];
				texOrder[j] = texOrder[j - 1];
				order[j] = order[j - 1];
			}
			pipeKeys[lo] = pk;
			texOrder[lo] = to;
			order[lo] = ord;
		}

		// In-place cycle permutation: touches only elements whose position actually changed.
		for (int i = 0; i < n; i++) {
			int src = order[i];
			if (src < 0 || src == i) {
				continue;
			}
			GuiElementRenderState saved = list.get(i);
			int dst = i;
			while (true) {
				int next = order[dst];
				order[dst] = -1;
				if (next == i) {
					list.set(dst, saved);
					break;
				}
				list.set(dst, list.get(next));
				dst = next;
			}
		}
		return true;
	}
}
