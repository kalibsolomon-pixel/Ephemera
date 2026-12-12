package com.ephemera.render.engine;

import com.mojang.blaze3d.systems.RenderSystem;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.RandomAccess;

/**
 * Render-thread 8-slot re-entrant {@link Iterator} pool for hot read-only {@link RandomAccess}
 * {@code for-each} loops ({@code LivingEntityRenderer.submit}, {@code FogRenderer},
 * {@code RenderTypeFeatureRenderer.prepareGroup}, {@code PreparedRenderType.draw}).
 *
 * <p>Slots self-release as soon as {@link Iterator#hasNext()} observes completion; {@link #resetFrame()}
 * reclaims any slot abandoned by an early {@code break} (e.g. {@code FogRenderer.setupFog}) or
 * thrown exception so no list reference can ever leak across frames. Empty lists return
 * {@link Collections#emptyIterator()} on any thread, and off-thread, non-{@link RandomAccess}, or
 * depth &gt; 8 callers fall back seamlessly to {@link List#iterator()}.
 */
public final class ReusableListIterators {
	private static final int POOL_SIZE = 8;
	private static final ListIter[] POOL = new ListIter[POOL_SIZE];
	static {
		for (int i = 0; i < POOL_SIZE; i++) {
			POOL[i] = new ListIter(i);
		}
	}

	private static volatile Thread renderThread;
	private static int activeMask;

	private ReusableListIterators() {}

	@SuppressWarnings("unchecked")
	public static <T> Iterator<T> acquire(List<T> list) {
		int size = list.size();
		if (size == 0) {
			return Collections.emptyIterator();
		}
		if (!(list instanceof RandomAccess) || !isOnRenderThread()) {
			return list.iterator();
		}
		int mask = activeMask;
		int slot = Integer.numberOfTrailingZeros(~mask);
		if (slot >= POOL_SIZE) {
			return list.iterator();
		}
		activeMask = mask | (1 << slot);
		ListIter it = POOL[slot];
		it.list = list;
		it.size = size;
		it.index = 0;
		return (Iterator<T>) it;
	}

	/** Reclaims any slots abandoned by early breaks or exceptions at frame boundary. */
	public static void resetFrame() {
		if (!isOnRenderThread()) {
			return;
		}
		int mask = activeMask;
		if (mask == 0) {
			return;
		}
		activeMask = 0;
		for (int i = 0; mask != 0; i++, mask >>>= 1) {
			if ((mask & 1) != 0) {
				ListIter it = POOL[i];
				it.list = null;
				it.size = 0;
				it.index = 0;
			}
		}
	}

	/** Package-private test hook to bind the current thread without booting {@link RenderSystem}. */
	static void bindCurrentThreadForTest() {
		renderThread = Thread.currentThread();
		resetFrame();
	}

	/** Package-private test hook inspecting active slot count. */
	static int activeCountForTest() {
		return Integer.bitCount(activeMask);
	}

	private static boolean isOnRenderThread() {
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

	private static final class ListIter implements Iterator<Object> {
		private final int clearBit;
		List<?> list;
		int size;
		int index;

		ListIter(int slot) {
			this.clearBit = ~(1 << slot);
		}

		@Override
		public boolean hasNext() {
			if (this.index < this.size) {
				return true;
			}
			this.list = null;
			this.size = 0;
			this.index = 0;
			activeMask &= this.clearBit;
			return false;
		}

		@Override
		public Object next() {
			int i = this.index;
			if (i >= this.size) {
				throw new NoSuchElementException();
			}
			this.index = i + 1;
			return this.list.get(i);
		}
	}
}
