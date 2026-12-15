package com.ephemera.render.backend;

import java.util.AbstractSet;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * Zero-allocation snapshot {@link Set} view over an {@link java.util.IdentityHashMap}'s entries
 * for sequential render-thread loops that consume {@code entry.getKey()} and {@code entry.getValue()}
 * synchronously without retaining the {@link Map.Entry} object (such as
 * {@code FeatureRenderDispatcher.prepareFrameWithContext}, eliminating ~2.1 MB/6 s of
 * {@code IdentityHashMap$EntryIterator} + {@code EntryIterator$Entry} allocations).
 *
 * <p>Uses {@link Map#forEach(BiConsumer)} (which walks {@code IdentityHashMap}'s backing array
 * directly with zero iterator/entry allocations) into reusable key/value arrays and yields one
 * reusable {@link Map.Entry} instance. Nested or off-thread callers seamlessly fall back to
 * {@link Map#entrySet()}.
 */
public final class IdentityMapFastEntrySet<K, V> extends AbstractSet<Map.Entry<K, V>> {
	private final Thread ownerThread;
	private final FastIterator iterator = new FastIterator();
	private final ReusableEntry entry = new ReusableEntry();
	private final BiConsumer<K, V> collector = this::append;
	private Object[] keys = new Object[16];
	private Object[] values = new Object[16];
	private int count;
	private boolean inUse;

	public IdentityMapFastEntrySet() {
		this(Thread.currentThread());
	}

	public IdentityMapFastEntrySet(Thread ownerThread) {
		this.ownerThread = ownerThread;
	}

	private void append(K key, V value) {
		int idx = this.count;
		if (idx == this.keys.length) {
			int next = idx * 2;
			this.keys = Arrays.copyOf(this.keys, next);
			this.values = Arrays.copyOf(this.values, next);
		}
		this.keys[idx] = key;
		this.values[idx] = value;
		this.count = idx + 1;
	}

	public Set<Map.Entry<K, V>> snapshot(Map<K, V> map) {
		if (map.isEmpty()) {
			return Set.of();
		}
		if (Thread.currentThread() != this.ownerThread || this.inUse) {
			return map.entrySet();
		}
		this.inUse = true;
		this.count = 0;
		try {
			map.forEach(this.collector);
		} catch (Throwable t) {
			clearSlots();
			this.inUse = false;
			throw t;
		}
		this.iterator.index = 0;
		return this;
	}

	private void clearSlots() {
		int n = this.count;
		if (n > 0) {
			Arrays.fill(this.keys, 0, n, null);
			Arrays.fill(this.values, 0, n, null);
			this.count = 0;
		}
		this.entry.key = null;
		this.entry.value = null;
	}

	@Override
	public Iterator<Map.Entry<K, V>> iterator() {
		return this.iterator;
	}

	@Override
	public int size() {
		return this.count;
	}

	private final class FastIterator implements Iterator<Map.Entry<K, V>> {
		private int index;

		@Override
		public boolean hasNext() {
			if (this.index < count) {
				return true;
			}
			clearSlots();
			inUse = false;
			return false;
		}

		@Override
		public Map.Entry<K, V> next() {
			int i = this.index;
			if (i >= count) {
				clearSlots();
				inUse = false;
				throw new NoSuchElementException();
			}
			this.index = i + 1;
			entry.key = keys[i];
			entry.value = values[i];
			return entry;
		}
	}

	private final class ReusableEntry implements Map.Entry<K, V> {
		private Object key;
		private Object value;

		@Override
		@SuppressWarnings("unchecked")
		public K getKey() {
			return (K) this.key;
		}

		@Override
		@SuppressWarnings("unchecked")
		public V getValue() {
			return (V) this.value;
		}

		@Override
		public V setValue(V value) {
			throw new UnsupportedOperationException();
		}
	}
}
