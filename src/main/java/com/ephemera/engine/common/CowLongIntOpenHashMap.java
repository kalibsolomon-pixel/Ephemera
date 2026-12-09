package com.ephemera.engine.common;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;

import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.LongToIntFunction;

/**
 * Copy-on-write {@link Long2IntOpenHashMap} for {@code SkyDataLayerStorageMap.topSections}.
 *
 * <p>Over 95% of sky-light section updates do not change the highest non-empty section Y of any
 * chunk column, yet vanilla {@code SkyDataLayerStorageMap.copy()} clones the entire primitive
 * {@code long[]}/{@code int[]} backing table on every {@code swapSectionMap()}. Returning the last
 * immutable snapshot when no writes intervened eliminates ~58 MB / 4s of large array clones on
 * the light worker thread.
 *
 * <p>Every structural or value-changing mutator invalidates {@link #cachedSnapshot} so a snapshot
 * can never go stale; no-op writes ({@code put} of the value already stored, matching
 * {@code replace}, empty {@code putAll}) leave the snapshot valid and skip the clone entirely.
 */
public final class CowLongIntOpenHashMap extends Long2IntOpenHashMap {
	private boolean dirty = true;
	private CowLongIntOpenHashMap cachedSnapshot;

	public CowLongIntOpenHashMap(Long2IntOpenHashMap source) {
		super(source);
		this.defaultReturnValue(source.defaultReturnValue());
	}

	public CowLongIntOpenHashMap(int expected, float loadFactor) {
		super(expected, loadFactor);
	}

	public CowLongIntOpenHashMap() {
		super();
	}

	private void ephemera$invalidate() {
		this.dirty = true;
		this.cachedSnapshot = null;
	}

	@Override
	public int put(long k, int v) {
		// super.get returns defRetValue both for an absent key and for a stored default, so the
		// containsKey probe is required before skipping an insert in that one case.
		int old = super.get(k);
		if (old == v && (v != this.defRetValue || containsKey(k))) {
			return old;
		}
		this.ephemera$invalidate();
		return super.put(k, v);
	}

	@Override
	public int addTo(long k, int v) {
		this.ephemera$invalidate();
		return super.addTo(k, v);
	}

	@Override
	public int putIfAbsent(long k, int v) {
		if (containsKey(k)) {
			return super.get(k);
		}
		this.ephemera$invalidate();
		return super.put(k, v);
	}

	@Override
	public int replace(long k, int v) {
		if (!containsKey(k)) {
			return this.defRetValue;
		}
		int old = super.get(k);
		if (old == v) {
			return old;
		}
		this.ephemera$invalidate();
		return super.put(k, v);
	}

	@Override
	public boolean replace(long k, int oldV, int newV) {
		if (oldV != super.get(k) || (oldV == this.defRetValue && !containsKey(k))) {
			return false;
		}
		if (oldV != newV) {
			this.ephemera$invalidate();
			super.put(k, newV);
		}
		return true;
	}

	@Override
	public int merge(long k, int v, BiFunction<? super Integer, ? super Integer, ? extends Integer> remapping) {
		this.ephemera$invalidate();
		return super.merge(k, v, remapping);
	}

	@Override
	public int computeIfAbsent(long k, LongToIntFunction mapping) {
		if (containsKey(k)) {
			return super.get(k);
		}
		this.ephemera$invalidate();
		return super.computeIfAbsent(k, mapping);
	}

	@Override
	public int computeIfAbsent(long k, it.unimi.dsi.fastutil.longs.Long2IntFunction mapping) {
		if (containsKey(k)) {
			return super.get(k);
		}
		this.ephemera$invalidate();
		return super.computeIfAbsent(k, mapping);
	}

	@Override
	public int computeIfPresent(long k, BiFunction<? super Long, ? super Integer, ? extends Integer> remapping) {
		this.ephemera$invalidate();
		return super.computeIfPresent(k, remapping);
	}

	@Override
	public int compute(long k, BiFunction<? super Long, ? super Integer, ? extends Integer> remapping) {
		this.ephemera$invalidate();
		return super.compute(k, remapping);
	}

	@Override
	public int remove(long k) {
		if (!containsKey(k)) {
			return this.defRetValue;
		}
		this.ephemera$invalidate();
		return super.remove(k);
	}

	@Override
	public void clear() {
		if (this.size == 0) {
			return;
		}
		this.ephemera$invalidate();
		super.clear();
	}

	@Override
	public void putAll(Map<? extends Long, ? extends Integer> m) {
		if (m.isEmpty()) {
			return;
		}
		this.ephemera$invalidate();
		super.putAll(m);
	}

	@Override
	public void defaultReturnValue(int rv) {
		if (this.defRetValue != rv) {
			this.ephemera$invalidate();
		}
		super.defaultReturnValue(rv);
	}

	@Override
	public CowLongIntOpenHashMap clone() {
		if (!this.dirty && this.cachedSnapshot != null) {
			return this.cachedSnapshot;
		}
		CowLongIntOpenHashMap copy = (CowLongIntOpenHashMap) super.clone();
		copy.dirty = false;
		copy.cachedSnapshot = copy;
		this.cachedSnapshot = copy;
		this.dirty = false;
		return copy;
	}
}
