package com.ephemera.core.render;

import java.util.Arrays;
import java.util.Objects;

/**
 * Render-thread memo for recomputable render-type properties. Short-lived render types must
 * never retain a session's worth of skins or trigger a table resize in prepareFrame.
 * Each bucket holds four identity pairs, most recently inserted first.
 */
public final class RenderTypeMemo<K, V> {
	private static final int WAYS = 4;
	private static final int BUCKETS = 1024;
	private final Object[] entries = new Object[BUCKETS * WAYS * 2];

	private static int bucket(Object key) {
		int hash = System.identityHashCode(key);
		return ((hash ^ (hash >>> 16)) & (BUCKETS - 1)) * (WAYS * 2);
	}

	@SuppressWarnings("unchecked")
	public V get(K key) {
		int base = bucket(key);
		for (int i = base; i < base + WAYS * 2; i += 2) {
			Object candidate = entries[i];
			if (candidate == null) break;
			if (candidate == key) return (V) entries[i + 1];
		}
		return null;
	}

	public void put(K key, V value) {
		int base = bucket(Objects.requireNonNull(key));
		int last = base;
		while (last < base + (WAYS - 1) * 2 && entries[last] != null && entries[last] != key) {
			last += 2;
		}
		if (last > base) System.arraycopy(entries, base, entries, base + 2, last - base);
		entries[base] = key;
		entries[base + 1] = value;
	}

	public void clear() {
		Arrays.fill(entries, null);
	}
}
