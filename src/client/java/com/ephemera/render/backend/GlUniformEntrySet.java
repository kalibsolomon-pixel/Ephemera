package com.ephemera.render.backend;

import java.util.AbstractSet;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * Array-backed read-only set with a reusable render-thread iterator, eliminating per-draw
 * {@code LinkedHashMap$LinkedEntryIterator} allocations in {@code GlCommandEncoder.trySetup}.
 */
public final class GlUniformEntrySet<E> extends AbstractSet<E> {
	private final E[] entries;
	private final ReusableIter reusable = new ReusableIter();
	private boolean inUse;

	public GlUniformEntrySet(E[] entries) {
		this.entries = entries;
	}

	public void resetReusable() {
		this.inUse = false;
		this.reusable.index = 0;
	}

	@Override
	public Iterator<E> iterator() {
		if (!this.inUse) {
			this.inUse = true;
			this.reusable.index = 0;
			return this.reusable;
		}
		return new FreshIter();
	}

	@Override
	public int size() {
		return this.entries.length;
	}

	private final class ReusableIter implements Iterator<E> {
		int index;

		@Override
		public boolean hasNext() {
			if (this.index < entries.length) {
				return true;
			}
			inUse = false;
			return false;
		}

		@Override
		public E next() {
			int i = this.index;
			if (i >= entries.length) {
				inUse = false;
				throw new NoSuchElementException();
			}
			this.index = i + 1;
			return entries[i];
		}
	}

	private final class FreshIter implements Iterator<E> {
		int index;

		@Override
		public boolean hasNext() {
			return this.index < entries.length;
		}

		@Override
		public E next() {
			int i = this.index;
			if (i >= entries.length) {
				throw new NoSuchElementException();
			}
			this.index = i + 1;
			return entries[i];
		}
	}
}
