package com.ephemera.core.render;

import java.util.AbstractSet;
import java.util.Arrays;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.function.BiConsumer;

/**
 * Compact array-backed {@link java.util.Set} of small shader uniform/sampler names that
 * allocates zero entry nodes on {@link #add} / {@link #clear} and implements {@link BiConsumer}
 * so {@code Map.forEach(set)} populates it without allocating a {@code KeyIterator}.
 */
public final class SmallNameSet extends AbstractSet<String> implements BiConsumer<String, Object> {
	private String[] items;
	private int size;
	private boolean hasNull;

	public SmallNameSet(int initialCapacity) {
		this.items = new String[Math.max(8, initialCapacity)];
	}

	@Override
	public int size() {
		return size + (hasNull ? 1 : 0);
	}

	@Override
	public boolean isEmpty() {
		return size == 0 && !hasNull;
	}

	@Override
	public boolean contains(Object o) {
		if (o == null) {
			return hasNull;
		}
		if (!(o instanceof String s)) {
			return false;
		}
		return indexOf(s) >= 0;
	}

	@Override
	public boolean add(String s) {
		if (s == null) {
			if (hasNull) {
				return false;
			}
			hasNull = true;
			return true;
		}
		if (indexOf(s) >= 0) {
			return false;
		}
		int n = size;
		if (n == items.length) {
			items = Arrays.copyOf(items, n << 1);
		}
		items[n] = s;
		size = n + 1;
		return true;
	}

	@Override
	public void accept(String key, Object ignoredValue) {
		add(key);
	}

	@Override
	public boolean remove(Object o) {
		if (o == null) {
			if (!hasNull) {
				return false;
			}
			hasNull = false;
			return true;
		}
		if (!(o instanceof String s)) {
			return false;
		}
		int idx = indexOf(s);
		if (idx < 0) {
			return false;
		}
		int last = --size;
		items[idx] = items[last];
		items[last] = null;
		return true;
	}

	@Override
	public void clear() {
		if (size > 0) {
			Arrays.fill(items, 0, size, null);
			size = 0;
		}
		hasNull = false;
	}

	private int indexOf(String s) {
		String[] arr = items;
		for (int i = 0, n = size; i < n; i++) {
			String cur = arr[i];
			if (cur == s || cur.equals(s)) {
				return i;
			}
		}
		return -1;
	}

	@Override
	public Iterator<String> iterator() {
		return new Iterator<>() {
			private int cursor;
			private boolean nullPending = hasNull;
			private int lastRet = -1;
			private boolean lastWasNull;

			@Override
			public boolean hasNext() {
				return cursor < size || nullPending;
			}

			@Override
			public String next() {
				if (cursor < size) {
					lastRet = cursor;
					lastWasNull = false;
					return items[cursor++];
				}
				if (nullPending) {
					nullPending = false;
					lastRet = -1;
					lastWasNull = true;
					return null;
				}
				throw new NoSuchElementException();
			}

			@Override
			public void remove() {
				if (lastWasNull) {
					hasNull = false;
					lastWasNull = false;
					return;
				}
				if (lastRet < 0) {
					throw new IllegalStateException();
				}
				int last = --size;
				items[lastRet] = items[last];
				items[last] = null;
				cursor = lastRet;
				lastRet = -1;
			}
		};
	}
}
