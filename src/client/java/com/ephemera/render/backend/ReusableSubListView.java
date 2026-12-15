package com.ephemera.render.backend;

import com.mojang.blaze3d.systems.RenderSystem;
import java.util.AbstractList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.RandomAccess;
import org.jspecify.annotations.Nullable;

/**
 * Reusable zero-allocation {@link RandomAccess} slice view replacing {@link List#subList} inside
 * {@code FeatureRenderDispatcher$PreparedGroup.sliceUnchecked} (~2.1 MB / 6 s of
 * {@code ArrayList$SubList} churn per scene).
 *
 * <p>Uses a 4-slot render-thread ring so even nested group calls never alias, and clears backing
 * list references on {@link #clear()} during world unload.
 */
public final class ReusableSubListView<E> extends AbstractList<E> implements RandomAccess {
	private static final int RING_SIZE = 4;
	private static final ReusableSubListView<?>[] RING = new ReusableSubListView<?>[RING_SIZE];
	private static int ringNext;
	private static volatile @Nullable Thread renderThread;

	static {
		for (int i = 0; i < RING_SIZE; i++) {
			RING[i] = new ReusableSubListView<>();
		}
	}

	private @Nullable List<E> backing;
	private int offset;
	private int count;
	private final ReusableIter iter = new ReusableIter();
	private boolean iterActive;

	private final class ReusableIter implements Iterator<E> {
		private int cursor;

		@Override
		public boolean hasNext() {
			if (this.cursor < count) {
				return true;
			}
			iterActive = false;
			return false;
		}

		@Override
		public E next() {
			int i = this.cursor;
			if (i >= count) {
				iterActive = false;
				throw new NoSuchElementException();
			}
			this.cursor = i + 1;
			if (this.cursor >= count) {
				iterActive = false;
			}
			return backing.get(offset + i);
		}
	}

	private ReusableSubListView() {}

	private static boolean isRenderThread() {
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

	@SuppressWarnings("unchecked")
	public static <E> List<E> view(List<E> list, int fromIndex, int toIndex) {
		if (!isRenderThread() || !(list instanceof RandomAccess)) {
			return list.subList(fromIndex, toIndex);
		}
		if (fromIndex < 0 || toIndex > list.size() || fromIndex > toIndex) {
			throw new IndexOutOfBoundsException("fromIndex=" + fromIndex + ", toIndex=" + toIndex + ", size=" + list.size());
		}
		int slot = ringNext;
		ringNext = (slot + 1) & (RING_SIZE - 1);
		ReusableSubListView<E> view = (ReusableSubListView<E>) RING[slot];
		view.backing = list;
		view.offset = fromIndex;
		view.count = toIndex - fromIndex;
		view.iterActive = false;
		return view;
	}

	public static void clearRing() {
		if (isRenderThread()) {
			for (int i = 0; i < RING_SIZE; i++) {
				RING[i].backing = null;
				RING[i].offset = 0;
				RING[i].count = 0;
				RING[i].iterActive = false;
			}
			ringNext = 0;
		}
	}

	@Override
	public E get(int index) {
		if (index < 0 || index >= this.count) {
			throw new IndexOutOfBoundsException(index);
		}
		return this.backing.get(this.offset + index);
	}

	@Override
	public int size() {
		return this.count;
	}

	@Override
	public boolean isEmpty() {
		return this.count == 0;
	}

	@Override
	public Iterator<E> iterator() {
		if (!this.iterActive) {
			this.iterActive = this.count > 0;
			this.iter.cursor = 0;
			return this.iter;
		}
		return super.iterator();
	}

	static void bindRenderThreadForTest(@Nullable Thread t) {
		renderThread = t;
	}

	static void resetForTest() {
		for (int i = 0; i < RING_SIZE; i++) {
			RING[i].backing = null;
			RING[i].offset = 0;
			RING[i].count = 0;
		}
		ringNext = 0;
	}
}
