package com.ephemera.core.render;

import java.util.AbstractCollection;
import java.util.AbstractSet;
import java.util.Arrays;
import java.util.Collection;
import java.util.ConcurrentModificationException;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Node-free, open-addressed flat-array {@link HashMap} specialization for small {@code String}-keyed
 * shader uniform and sampler binding maps (typically 4–16 entries per render pass).
 *
 * <p>Extends {@link HashMap} with {@code super(0)} so bytecode expecting a concrete
 * {@code HashMap} field (such as MC 26.2 {@code GlRenderPass.uniforms}/{@code samplers}) accepts
 * it directly while every public {@link HashMap} operation probes a power-of-2 flat table
 * ({@code load <= 0.5}, reference-equality fast path for interned shader uniform literals,
 * backward-shift deletion with zero tombstones, dedicated null-key slot) without allocating
 * {@code HashMap$Node} entries on {@link #put} or {@link #clear}.
 */
public final class SmallStringMap<V> extends HashMap<String, V> {
	private String[] keys;
	private Object[] values;
	private int mask;
	private int maxFill;
	private int count; // non-null entries + (hasNullKey ? 1 : 0)
	private boolean hasNullKey;
	private Object nullValue;
	private int sModCount;
	private transient Set<String> keySetView;
	private transient Collection<V> valuesView;
	private transient Set<Map.Entry<String, V>> entrySetView;

	public SmallStringMap(int initialCapacity) {
		super(0);
		int cap = tableSizeFor(Math.max(16, initialCapacity));
		this.keys = new String[cap];
		this.values = new Object[cap];
		this.mask = cap - 1;
		this.maxFill = cap >>> 1;
	}

	private static int tableSizeFor(int cap) {
		int n = Integer.highestOneBit(Math.max(16, cap) - 1) << 1;
		return Math.max(16, n);
	}

	private static int mix(int h) {
		return h ^ (h >>> 16);
	}

	public int capacity() {
		return keys.length;
	}

	/** Returns slot index for non-null String key, or {@code -1} if absent. */
	private int findNonNull(String s) {
		String[] ks = keys;
		int m = mask;
		int slot = mix(s.hashCode()) & m;
		while (true) {
			String cur = ks[slot];
			if (cur == null) {
				return -1;
			}
			if (cur == s || cur.equals(s)) {
				return slot;
			}
			slot = (slot + 1) & m;
		}
	}

	/** Inserts a non-null key known not to be present; caller guarantees capacity. */
	private void insertNewNonNull(String key, V value) {
		int nonNullCount = hasNullKey ? count - 1 : count;
		if (nonNullCount >= maxFill) {
			rehash(keys.length << 1);
		}
		String[] ks = keys;
		int m = mask;
		int slot = mix(key.hashCode()) & m;
		while (ks[slot] != null) {
			slot = (slot + 1) & m;
		}
		ks[slot] = key;
		values[slot] = value;
		count++;
		sModCount++;
	}

	private void rehash(int newCap) {
		String[] oldKeys = keys;
		Object[] oldValues = values;
		String[] newKeys = new String[newCap];
		Object[] newValues = new Object[newCap];
		int m = newCap - 1;
		for (int i = 0, len = oldKeys.length; i < len; i++) {
			String k = oldKeys[i];
			if (k != null) {
				int slot = mix(k.hashCode()) & m;
				while (newKeys[slot] != null) {
					slot = (slot + 1) & m;
				}
				newKeys[slot] = k;
				newValues[slot] = oldValues[i];
			}
		}
		this.keys = newKeys;
		this.values = newValues;
		this.mask = m;
		this.maxFill = newCap >>> 1;
	}

	/** Backward-shift deletion preserving linear-probe invariants with zero tombstones. */
	@SuppressWarnings("unchecked")
	private V removeSlot(int pos) {
		String[] ks = keys;
		Object[] vs = values;
		int m = mask;
		V old = (V) vs[pos];
		int last;
		while (true) {
			last = pos;
			pos = (pos + 1) & m;
			while (true) {
				String curr = ks[pos];
				if (curr == null) {
					ks[last] = null;
					vs[last] = null;
					count--;
					sModCount++;
					return old;
				}
				int slot = mix(curr.hashCode()) & m;
				if (last <= pos ? (last >= slot || slot > pos) : (last >= slot && slot > pos)) {
					break;
				}
				pos = (pos + 1) & m;
			}
			ks[last] = ks[pos];
			vs[last] = vs[pos];
		}
	}

	@SuppressWarnings("unchecked")
	private V removeNullKey() {
		V old = (V) nullValue;
		hasNullKey = false;
		nullValue = null;
		count--;
		sModCount++;
		return old;
	}

	@Override
	public int size() {
		return count;
	}

	@Override
	public boolean isEmpty() {
		return count == 0;
	}

	@Override
	@SuppressWarnings("unchecked")
	public V get(Object key) {
		if (key == null) {
			return hasNullKey ? (V) nullValue : null;
		}
		if (!(key instanceof String s)) {
			return null;
		}
		int idx = findNonNull(s);
		return idx >= 0 ? (V) values[idx] : null;
	}

	@Override
	@SuppressWarnings("unchecked")
	public V getOrDefault(Object key, V defaultValue) {
		if (key == null) {
			return hasNullKey ? (V) nullValue : defaultValue;
		}
		if (!(key instanceof String s)) {
			return defaultValue;
		}
		int idx = findNonNull(s);
		return idx >= 0 ? (V) values[idx] : defaultValue;
	}

	@Override
	public boolean containsKey(Object key) {
		if (key == null) {
			return hasNullKey;
		}
		return key instanceof String s && findNonNull(s) >= 0;
	}

	@Override
	public boolean containsValue(Object value) {
		if (hasNullKey && Objects.equals(nullValue, value)) {
			return true;
		}
		String[] ks = keys;
		Object[] vs = values;
		for (int i = 0, len = ks.length; i < len; i++) {
			if (ks[i] != null && Objects.equals(vs[i], value)) {
				return true;
			}
		}
		return false;
	}

	@Override
	@SuppressWarnings("unchecked")
	public V put(String key, V value) {
		if (key == null) {
			if (hasNullKey) {
				V prev = (V) nullValue;
				nullValue = value;
				return prev;
			}
			hasNullKey = true;
			nullValue = value;
			count++;
			sModCount++;
			return null;
		}
		String[] ks = keys;
		int m = mask;
		int slot = mix(key.hashCode()) & m;
		while (true) {
			String cur = ks[slot];
			if (cur == null) {
				int nonNullCount = hasNullKey ? count - 1 : count;
				if (nonNullCount >= maxFill) {
					rehash(ks.length << 1);
					insertNewNonNullUnchecked(key, value);
					return null;
				}
				ks[slot] = key;
				values[slot] = value;
				count++;
				sModCount++;
				return null;
			}
			if (cur == key || cur.equals(key)) {
				V prev = (V) values[slot];
				values[slot] = value;
				return prev;
			}
			slot = (slot + 1) & m;
		}
	}

	private void insertNewNonNullUnchecked(String key, V value) {
		String[] ks = keys;
		int m = mask;
		int slot = mix(key.hashCode()) & m;
		while (ks[slot] != null) {
			slot = (slot + 1) & m;
		}
		ks[slot] = key;
		values[slot] = value;
		count++;
		sModCount++;
	}

	@Override
	@SuppressWarnings("unchecked")
	public V putIfAbsent(String key, V value) {
		if (key == null) {
			if (hasNullKey) {
				V prev = (V) nullValue;
				if (prev != null) {
					return prev;
				}
				nullValue = value;
				return null;
			}
			hasNullKey = true;
			nullValue = value;
			count++;
			sModCount++;
			return null;
		}
		int idx = findNonNull(key);
		if (idx >= 0) {
			V prev = (V) values[idx];
			if (prev != null) {
				return prev;
			}
			values[idx] = value;
			return null;
		}
		insertNewNonNull(key, value);
		return null;
	}

	@Override
	public void putAll(Map<? extends String, ? extends V> m) {
		Objects.requireNonNull(m);
		for (Map.Entry<? extends String, ? extends V> e : m.entrySet()) {
			put(e.getKey(), e.getValue());
		}
	}

	@Override
	public V remove(Object key) {
		if (key == null) {
			return hasNullKey ? removeNullKey() : null;
		}
		if (!(key instanceof String s)) {
			return null;
		}
		int idx = findNonNull(s);
		return idx >= 0 ? removeSlot(idx) : null;
	}

	@Override
	public boolean remove(Object key, Object value) {
		if (key == null) {
			if (hasNullKey && Objects.equals(nullValue, value)) {
				removeNullKey();
				return true;
			}
			return false;
		}
		if (!(key instanceof String s)) {
			return false;
		}
		int idx = findNonNull(s);
		if (idx >= 0 && Objects.equals(values[idx], value)) {
			removeSlot(idx);
			return true;
		}
		return false;
	}

	@Override
	public boolean replace(String key, V oldValue, V newValue) {
		if (key == null) {
			if (hasNullKey && Objects.equals(nullValue, oldValue)) {
				nullValue = newValue;
				return true;
			}
			return false;
		}
		int idx = findNonNull(key);
		if (idx >= 0 && Objects.equals(values[idx], oldValue)) {
			values[idx] = newValue;
			return true;
		}
		return false;
	}

	@Override
	@SuppressWarnings("unchecked")
	public V replace(String key, V value) {
		if (key == null) {
			if (hasNullKey) {
				V prev = (V) nullValue;
				nullValue = value;
				return prev;
			}
			return null;
		}
		int idx = findNonNull(key);
		if (idx >= 0) {
			V prev = (V) values[idx];
			values[idx] = value;
			return prev;
		}
		return null;
	}

	@Override
	@SuppressWarnings("unchecked")
	public V computeIfAbsent(String key, Function<? super String, ? extends V> mappingFunction) {
		Objects.requireNonNull(mappingFunction);
		boolean present;
		int idx = -1;
		if (key == null) {
			present = hasNullKey;
			if (present && nullValue != null) {
				return (V) nullValue;
			}
		} else {
			idx = findNonNull(key);
			present = idx >= 0;
			if (present && values[idx] != null) {
				return (V) values[idx];
			}
		}
		int mc = sModCount;
		V newVal = mappingFunction.apply(key);
		if (mc != sModCount) {
			throw new ConcurrentModificationException();
		}
		if (newVal == null) {
			return null;
		}
		if (key == null) {
			if (present) {
				nullValue = newVal;
			} else {
				hasNullKey = true;
				nullValue = newVal;
				count++;
				sModCount++;
			}
		} else if (present) {
			values[idx] = newVal;
		} else {
			insertNewNonNull(key, newVal);
		}
		return newVal;
	}

	@Override
	@SuppressWarnings("unchecked")
	public V computeIfPresent(String key, BiFunction<? super String, ? super V, ? extends V> remappingFunction) {
		Objects.requireNonNull(remappingFunction);
		int idx = -1;
		V oldVal;
		if (key == null) {
			if (!hasNullKey || nullValue == null) {
				return null;
			}
			oldVal = (V) nullValue;
		} else {
			idx = findNonNull(key);
			if (idx < 0 || values[idx] == null) {
				return null;
			}
			oldVal = (V) values[idx];
		}
		int mc = sModCount;
		V newVal = remappingFunction.apply(key, oldVal);
		if (mc != sModCount) {
			throw new ConcurrentModificationException();
		}
		if (newVal != null) {
			if (key == null) {
				nullValue = newVal;
			} else {
				values[idx] = newVal;
			}
			return newVal;
		}
		if (key == null) {
			removeNullKey();
		} else {
			removeSlot(idx);
		}
		return null;
	}

	@Override
	@SuppressWarnings("unchecked")
	public V compute(String key, BiFunction<? super String, ? super V, ? extends V> remappingFunction) {
		Objects.requireNonNull(remappingFunction);
		int idx = -1;
		boolean present;
		V oldVal;
		if (key == null) {
			present = hasNullKey;
			oldVal = present ? (V) nullValue : null;
		} else {
			idx = findNonNull(key);
			present = idx >= 0;
			oldVal = present ? (V) values[idx] : null;
		}
		int mc = sModCount;
		V newVal = remappingFunction.apply(key, oldVal);
		if (mc != sModCount) {
			throw new ConcurrentModificationException();
		}
		if (newVal == null) {
			if (present) {
				if (key == null) {
					removeNullKey();
				} else {
					removeSlot(idx);
				}
			}
			return null;
		}
		if (key == null) {
			if (present) {
				nullValue = newVal;
			} else {
				hasNullKey = true;
				nullValue = newVal;
				count++;
				sModCount++;
			}
		} else if (present) {
			values[idx] = newVal;
		} else {
			insertNewNonNull(key, newVal);
		}
		return newVal;
	}

	@Override
	@SuppressWarnings("unchecked")
	public V merge(String key, V value, BiFunction<? super V, ? super V, ? extends V> remappingFunction) {
		Objects.requireNonNull(value);
		Objects.requireNonNull(remappingFunction);
		int idx = -1;
		boolean present;
		V oldVal;
		if (key == null) {
			present = hasNullKey;
			oldVal = present ? (V) nullValue : null;
		} else {
			idx = findNonNull(key);
			present = idx >= 0;
			oldVal = present ? (V) values[idx] : null;
		}
		V newVal;
		if (oldVal == null) {
			newVal = value;
		} else {
			int mc = sModCount;
			newVal = remappingFunction.apply(oldVal, value);
			if (mc != sModCount) {
				throw new ConcurrentModificationException();
			}
		}
		if (newVal == null) {
			if (present) {
				if (key == null) {
					removeNullKey();
				} else {
					removeSlot(idx);
				}
			}
			return null;
		}
		if (key == null) {
			if (present) {
				nullValue = newVal;
			} else {
				hasNullKey = true;
				nullValue = newVal;
				count++;
				sModCount++;
			}
		} else if (present) {
			values[idx] = newVal;
		} else {
			insertNewNonNull(key, newVal);
		}
		return newVal;
	}

	@Override
	public void clear() {
		if (count > 0) {
			Arrays.fill(keys, null);
			Arrays.fill(values, null);
			hasNullKey = false;
			nullValue = null;
			count = 0;
			sModCount++;
		}
	}

	@Override
	@SuppressWarnings("unchecked")
	public void forEach(BiConsumer<? super String, ? super V> action) {
		Objects.requireNonNull(action);
		int mc = sModCount;
		if (hasNullKey) {
			action.accept(null, (V) nullValue);
			if (sModCount != mc) {
				throw new ConcurrentModificationException();
			}
		}
		String[] ks = keys;
		Object[] vs = values;
		for (int i = 0, len = ks.length; i < len; i++) {
			String k = ks[i];
			if (k != null) {
				action.accept(k, (V) vs[i]);
				if (sModCount != mc) {
					throw new ConcurrentModificationException();
				}
			}
		}
	}

	@Override
	@SuppressWarnings("unchecked")
	public void replaceAll(BiFunction<? super String, ? super V, ? extends V> function) {
		Objects.requireNonNull(function);
		int mc = sModCount;
		if (hasNullKey) {
			V next = function.apply(null, (V) nullValue);
			if (sModCount != mc) {
				throw new ConcurrentModificationException();
			}
			nullValue = next;
		}
		String[] ks = keys;
		Object[] vs = values;
		for (int i = 0, len = ks.length; i < len; i++) {
			String k = ks[i];
			if (k != null) {
				V next = function.apply(k, (V) vs[i]);
				if (sModCount != mc) {
					throw new ConcurrentModificationException();
				}
				vs[i] = next;
			}
		}
	}

	@Override
	public Set<String> keySet() {
		Set<String> ks = keySetView;
		if (ks == null) {
			ks = new KeySetView();
			keySetView = ks;
		}
		return ks;
	}

	@Override
	public Collection<V> values() {
		Collection<V> vs = valuesView;
		if (vs == null) {
			vs = new ValuesView();
			valuesView = vs;
		}
		return vs;
	}

	@Override
	public Set<Map.Entry<String, V>> entrySet() {
		Set<Map.Entry<String, V>> es = entrySetView;
		if (es == null) {
			es = new EntrySetView();
			entrySetView = es;
		}
		return es;
	}

	@Override
	public boolean equals(Object o) {
		if (o == this) {
			return true;
		}
		if (!(o instanceof Map<?, ?> other) || other.size() != count) {
			return false;
		}
		try {
			if (hasNullKey) {
				Object v = nullValue;
				if (v == null) {
					if (other.get(null) != null || !other.containsKey(null)) {
						return false;
					}
				} else if (!v.equals(other.get(null))) {
					return false;
				}
			}
			String[] ks = keys;
			Object[] vs = values;
			for (int i = 0, len = ks.length; i < len; i++) {
				String k = ks[i];
				if (k != null) {
					Object v = vs[i];
					if (v == null) {
						if (other.get(k) != null || !other.containsKey(k)) {
							return false;
						}
					} else if (!v.equals(other.get(k))) {
						return false;
					}
				}
			}
		} catch (ClassCastException | NullPointerException unused) {
			return false;
		}
		return true;
	}

	@Override
	public int hashCode() {
		int h = hasNullKey ? Objects.hashCode(nullValue) : 0;
		String[] ks = keys;
		Object[] vs = values;
		for (int i = 0, len = ks.length; i < len; i++) {
			String k = ks[i];
			if (k != null) {
				h += k.hashCode() ^ Objects.hashCode(vs[i]);
			}
		}
		return h;
	}

	@Override
	public String toString() {
		if (count == 0) {
			return "{}";
		}
		StringBuilder sb = new StringBuilder(count * 24);
		sb.append('{');
		boolean first = true;
		if (hasNullKey) {
			sb.append("null=").append(nullValue == this ? "(this Map)" : nullValue);
			first = false;
		}
		String[] ks = keys;
		Object[] vs = values;
		for (int i = 0, len = ks.length; i < len; i++) {
			String k = ks[i];
			if (k != null) {
				if (!first) {
					sb.append(", ");
				}
				first = false;
				sb.append(k).append('=').append(vs[i] == this ? "(this Map)" : vs[i]);
			}
		}
		return sb.append('}').toString();
	}

	@Override
	public Object clone() {
		SmallStringMap<V> copy = new SmallStringMap<>(keys.length);
		System.arraycopy(keys, 0, copy.keys, 0, keys.length);
		System.arraycopy(values, 0, copy.values, 0, values.length);
		copy.count = count;
		copy.hasNullKey = hasNullKey;
		copy.nullValue = nullValue;
		return copy;
	}

	/**
	 * Descending-index iterator (fastutil {@code MapIterator} algorithm) over the open-addressed
	 * table + optional null slot. Walking from {@code keys.length - 1} down to {@code 0} keeps
	 * all unvisited slots strictly below {@code pos}; backward-shift deletion only moves an
	 * unvisited entry into the visited region when it wraps ({@code shiftPos < shiftLast}), in
	 * which case that key is queued in {@code wrapped} and yielded once the table scan finishes.
	 */
	private abstract class BaseIterator<T> implements Iterator<T> {
		private static final int NULL_SLOT = -1;
		private static final int WRAPPED_SLOT = -2;
		private static final int NONE = -3;

		private int pos = keys.length;
		private boolean visitNull = hasNullKey;
		private int remaining = count;
		private int last = NONE;
		private String lastKey;
		private int expectedModCount = sModCount;
		private String[] wrapped;
		private int wrappedIdx;
		private int wrappedCount;

		@Override
		public final boolean hasNext() {
			return remaining != 0;
		}

		final int nextEntrySlot() {
			if (sModCount != expectedModCount) {
				throw new ConcurrentModificationException();
			}
			if (remaining == 0) {
				throw new NoSuchElementException();
			}
			remaining--;
			if (visitNull) {
				visitNull = false;
				last = NULL_SLOT;
				lastKey = null;
				return NULL_SLOT;
			}
			String[] ks = keys;
			while (pos > 0) {
				int p = --pos;
				String k = ks[p];
				if (k != null) {
					last = p;
					lastKey = k;
					return p;
				}
			}
			if (wrappedIdx < wrappedCount) {
				String k = wrapped[wrappedIdx++];
				int slot = findNonNull(k);
				if (slot < 0) {
					throw new ConcurrentModificationException();
				}
				last = WRAPPED_SLOT;
				lastKey = k;
				return slot;
			}
			throw new ConcurrentModificationException();
		}

		@Override
		public final void remove() {
			if (last == NONE) {
				throw new IllegalStateException();
			}
			if (sModCount != expectedModCount) {
				throw new ConcurrentModificationException();
			}
			if (last == NULL_SLOT) {
				removeNullKey();
			} else if (last == WRAPPED_SLOT) {
				int slot = findNonNull(lastKey);
				if (slot >= 0) {
					removeSlot(slot);
				}
			} else {
				shiftKeysTrackingWrap(last);
			}
			last = NONE;
			lastKey = null;
			expectedModCount = sModCount;
		}

		private void shiftKeysTrackingWrap(int shiftPos) {
			String[] ks = keys;
			Object[] vs = values;
			int m = mask;
			int shiftLast;
			while (true) {
				shiftLast = shiftPos;
				shiftPos = (shiftPos + 1) & m;
				String curr;
				while (true) {
					curr = ks[shiftPos];
					if (curr == null) {
						ks[shiftLast] = null;
						vs[shiftLast] = null;
						count--;
						sModCount++;
						return;
					}
					int slot = mix(curr.hashCode()) & m;
					if (shiftLast <= shiftPos ? (shiftLast >= slot || slot > shiftPos) : (shiftLast >= slot && slot > shiftPos)) {
						break;
					}
					shiftPos = (shiftPos + 1) & m;
				}
				if (shiftPos < shiftLast) {
					// Entry wrapped from unvisited low slot (shiftPos < pos) into visited high slot
					// (shiftLast >= pos); record it so we yield it after the downward scan reaches 0.
					if (wrapped == null) {
						wrapped = new String[4];
					} else if (wrappedCount == wrapped.length) {
						wrapped = Arrays.copyOf(wrapped, wrappedCount << 1);
					}
					wrapped[wrappedCount++] = curr;
				}
				ks[shiftLast] = curr;
				vs[shiftLast] = vs[shiftPos];
			}
		}
	}

	private final class KeySetView extends AbstractSet<String> {
		@Override public int size() { return count; }
		@Override public void clear() { SmallStringMap.this.clear(); }
		@Override public boolean contains(Object o) { return containsKey(o); }
		@Override public boolean remove(Object o) {
			if (o == null) {
				if (!hasNullKey) return false;
				removeNullKey();
				return true;
			}
			if (!(o instanceof String s)) return false;
			int idx = findNonNull(s);
			if (idx < 0) return false;
			removeSlot(idx);
			return true;
		}
		@Override public Iterator<String> iterator() {
			return new BaseIterator<>() {
				@Override public String next() {
					int slot = nextEntrySlot();
					return slot < 0 ? null : keys[slot];
				}
			};
		}
	}

	private final class ValuesView extends AbstractCollection<V> {
		@Override public int size() { return count; }
		@Override public void clear() { SmallStringMap.this.clear(); }
		@Override public boolean contains(Object o) { return containsValue(o); }
		@Override public Iterator<V> iterator() {
			return new BaseIterator<>() {
				@Override @SuppressWarnings("unchecked") public V next() {
					int slot = nextEntrySlot();
					return (V) (slot < 0 ? nullValue : values[slot]);
				}
			};
		}
	}

	private final class EntrySetView extends AbstractSet<Map.Entry<String, V>> {
		@Override public int size() { return count; }
		@Override public void clear() { SmallStringMap.this.clear(); }
		@Override public boolean contains(Object o) {
			if (!(o instanceof Map.Entry<?, ?> e)) return false;
			Object k = e.getKey();
			if (k == null) {
				return hasNullKey && Objects.equals(nullValue, e.getValue());
			}
			if (!(k instanceof String s)) return false;
			int idx = findNonNull(s);
			return idx >= 0 && Objects.equals(values[idx], e.getValue());
		}
		@Override public boolean remove(Object o) {
			if (!(o instanceof Map.Entry<?, ?> e)) return false;
			return SmallStringMap.this.remove(e.getKey(), e.getValue());
		}
		@Override public Iterator<Map.Entry<String, V>> iterator() {
			return new BaseIterator<>() {
				@Override public Map.Entry<String, V> next() {
					int slot = nextEntrySlot();
					return new LiveEntry(slot < 0 ? null : keys[slot], slot);
				}
			};
		}
	}

	private final class LiveEntry implements Map.Entry<String, V> {
		private final String key;
		private int hint;

		LiveEntry(String key, int hint) {
			this.key = key;
			this.hint = hint;
		}

		private int resolve() {
			if (key == null) {
				return hasNullKey ? -1 : -2;
			}
			int h = hint;
			if (h >= 0 && h < keys.length && (keys[h] == key || key.equals(keys[h]))) {
				return h;
			}
			int idx = findNonNull(key);
			hint = idx;
			return idx >= 0 ? idx : -2;
		}

		@Override public String getKey() { return key; }

		@Override
		@SuppressWarnings("unchecked")
		public V getValue() {
			int idx = resolve();
			if (idx == -1) return (V) nullValue;
			return idx >= 0 ? (V) values[idx] : null;
		}

		@Override
		@SuppressWarnings("unchecked")
		public V setValue(V value) {
			int idx = resolve();
			if (idx == -2) {
				throw new IllegalStateException("Entry removed");
			}
			if (idx == -1) {
				V old = (V) nullValue;
				nullValue = value;
				return old;
			}
			V old = (V) values[idx];
			values[idx] = value;
			return old;
		}

		@Override
		public boolean equals(Object o) {
			if (!(o instanceof Map.Entry<?, ?> e)) return false;
			return Objects.equals(key, e.getKey()) && Objects.equals(getValue(), e.getValue());
		}

		@Override
		public int hashCode() {
			return Objects.hashCode(key) ^ Objects.hashCode(getValue());
		}
	}
}
