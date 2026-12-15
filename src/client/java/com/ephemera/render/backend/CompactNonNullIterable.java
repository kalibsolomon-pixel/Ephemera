package com.ephemera.render.backend;

import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * Compact, zero-allocation {@link Iterable} over non-null elements of a sparse array (such as
 * {@code FeatureRendererMap.renderers}). Rebuilds the dense snapshot only when the source array is
 * mutated, and reuses one non-nested {@link Iterator} on the owner thread while seamlessly falling
 * back to a fresh iterator on nested, off-thread, or interrupted traversals.
 */
public final class CompactNonNullIterable<T> implements Iterable<T> {
	private static final Object[] EMPTY = new Object[0];

	private final Thread ownerThread;
	private final ReusableIterator reusable = new ReusableIterator();
	private Object[] compact = EMPTY;

	public CompactNonNullIterable() {
		this(Thread.currentThread());
	}

	public CompactNonNullIterable(Thread ownerThread) {
		this.ownerThread = ownerThread;
	}

	public void rebuild(T[] sparse) {
		int count = 0;
		for (T elem : sparse) {
			if (elem != null) {
				count++;
			}
		}
		if (count == 0) {
			this.compact = EMPTY;
			return;
		}
		Object[] next = new Object[count];
		int out = 0;
		for (T elem : sparse) {
			if (elem != null) {
				next[out++] = elem;
			}
		}
		this.compact = next;
	}

	@Override
	public Iterator<T> iterator() {
		Object[] snapshot = this.compact;
		if (Thread.currentThread() == this.ownerThread && !this.reusable.inUse) {
			this.reusable.reset(snapshot);
			return this.reusable;
		}
		return new FreshIterator(snapshot);
	}

	private final class ReusableIterator implements Iterator<T> {
		private Object[] items = EMPTY;
		private int index;
		private boolean inUse;

		void reset(Object[] snapshot) {
			this.items = snapshot;
			this.index = 0;
			this.inUse = snapshot.length > 0;
		}

		@Override
		public boolean hasNext() {
			if (this.index < this.items.length) {
				return true;
			}
			this.items = EMPTY;
			this.inUse = false;
			return false;
		}

		@Override
		@SuppressWarnings("unchecked")
		public T next() {
			if (this.index >= this.items.length) {
				this.items = EMPTY;
				this.inUse = false;
				throw new NoSuchElementException();
			}
			T value = (T) this.items[this.index++];
			if (this.index >= this.items.length) {
				this.items = EMPTY;
				this.inUse = false;
			}
			return value;
		}
	}

	private final class FreshIterator implements Iterator<T> {
		private final Object[] items;
		private int index;

		FreshIterator(Object[] items) {
			this.items = items;
		}

		@Override
		public boolean hasNext() {
			return this.index < this.items.length;
		}

		@Override
		@SuppressWarnings("unchecked")
		public T next() {
			if (this.index >= this.items.length) {
				throw new NoSuchElementException();
			}
			return (T) this.items[this.index++];
		}
	}
}
