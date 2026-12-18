package com.ephemera.core.render;

import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;

import java.util.AbstractSet;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Compact {@link java.util.Set} of shader uniform/sampler names that keeps up to 16 entries in a
 * flat L1-resident array (identity-first linear scan, zero hashing, O(size) clear) and spills to
 * an {@link ObjectOpenHashSet} only when a pass exceeds 16 distinct names. Implements
 * {@link BiConsumer} so {@code Map.forEach(set)} populates it without allocating a
 * {@code KeyIterator}.
 */
public final class SmallNameSet extends AbstractSet<String> implements BiConsumer<String, Object> {
	private static final int INLINE_LIMIT = 16;

	private final String[] inline = new String[INLINE_LIMIT];
	private int inlineSize;
	private ObjectOpenHashSet<String> overflow;

	public SmallNameSet(int initialCapacity) {
		if (initialCapacity > INLINE_LIMIT) {
			// Still start inline; typical GL render passes only touch 1-8 dirty uniforms even when
			// pooled with a generous capacity hint.
		}
	}

	@Override
	public int size() {
		return overflow != null ? overflow.size() : inlineSize;
	}

	@Override
	public boolean isEmpty() {
		return overflow != null ? overflow.isEmpty() : inlineSize == 0;
	}

	@Override
	public boolean contains(Object o) {
		if (o != null && !(o instanceof String)) {
			return false;
		}
		if (overflow != null) {
			return overflow.contains(o);
		}
		String[] arr = inline;
		int n = inlineSize;
		for (int i = 0; i < n; i++) {
			String cur = arr[i];
			if (cur == o || (cur != null && cur.equals(o))) {
				return true;
			}
		}
		return false;
	}

	@Override
	public boolean add(String s) {
		if (overflow != null) {
			return overflow.add(s);
		}
		String[] arr = inline;
		int n = inlineSize;
		for (int i = 0; i < n; i++) {
			String cur = arr[i];
			if (cur == s || (cur != null && cur.equals(s))) {
				return false;
			}
		}
		if (n < INLINE_LIMIT) {
			arr[n] = s;
			inlineSize = n + 1;
			return true;
		}
		ObjectOpenHashSet<String> set = new ObjectOpenHashSet<>(32);
		for (int i = 0; i < INLINE_LIMIT; i++) {
			set.add(arr[i]);
			arr[i] = null;
		}
		inlineSize = 0;
		overflow = set;
		return set.add(s);
	}

	@Override
	public void accept(String key, Object ignoredValue) {
		add(key);
	}

	@Override
	public boolean remove(Object o) {
		if (o != null && !(o instanceof String)) {
			return false;
		}
		if (overflow != null) {
			return overflow.remove(o);
		}
		String[] arr = inline;
		int n = inlineSize;
		for (int i = 0; i < n; i++) {
			String cur = arr[i];
			if (cur == o || (cur != null && cur.equals(o))) {
				int last = n - 1;
				arr[i] = arr[last];
				arr[last] = null;
				inlineSize = last;
				return true;
			}
		}
		return false;
	}

	@Override
	public void clear() {
		if (overflow != null) {
			overflow.clear();
			overflow = null;
			return;
		}
		String[] arr = inline;
		int n = inlineSize;
		for (int i = 0; i < n; i++) {
			arr[i] = null;
		}
		inlineSize = 0;
	}

	@Override
	public void forEach(Consumer<? super String> action) {
		Objects.requireNonNull(action);
		if (overflow != null) {
			overflow.forEach(action);
			return;
		}
		String[] arr = inline;
		int n = inlineSize;
		for (int i = 0; i < n; i++) {
			action.accept(arr[i]);
		}
	}

	@Override
	public Iterator<String> iterator() {
		if (overflow != null) {
			return overflow.iterator();
		}
		return new InlineIterator();
	}

	private final class InlineIterator implements Iterator<String> {
		private int index;
		private int lastReturned = -1;

		@Override
		public boolean hasNext() {
			return index < inlineSize;
		}

		@Override
		public String next() {
			if (index >= inlineSize) {
				throw new NoSuchElementException();
			}
			lastReturned = index;
			return inline[index++];
		}

		@Override
		public void remove() {
			if (lastReturned < 0) {
				throw new IllegalStateException();
			}
			int last = inlineSize - 1;
			inline[lastReturned] = inline[last];
			inline[last] = null;
			inlineSize = last;
			index = lastReturned;
			lastReturned = -1;
		}
	}
}
