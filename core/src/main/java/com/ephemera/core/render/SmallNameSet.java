package com.ephemera.core.render;

import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;

import java.util.AbstractSet;
import java.util.Iterator;
import java.util.function.BiConsumer;

/**
 * Compact open-addressed {@link java.util.Set} of shader uniform/sampler names that
 * allocates zero entry nodes on {@link #add} / {@link #clear} and implements {@link BiConsumer}
 * so {@code Map.forEach(set)} populates it without allocating a {@code KeyIterator}.
 */
public final class SmallNameSet extends AbstractSet<String> implements BiConsumer<String, Object> {
	private final ObjectOpenHashSet<String> names;

	public SmallNameSet(int initialCapacity) {
		this.names = new ObjectOpenHashSet<>(Math.max(8, initialCapacity));
	}

	@Override
	public int size() {
		return names.size();
	}

	@Override
	public boolean isEmpty() {
		return names.isEmpty();
	}

	@Override
	public boolean contains(Object o) {
		return (o == null || o instanceof String) && names.contains(o);
	}

	@Override
	public boolean add(String s) {
		return names.add(s);
	}

	@Override
	public void accept(String key, Object ignoredValue) {
		add(key);
	}

	@Override
	public boolean remove(Object o) {
		return (o == null || o instanceof String) && names.remove(o);
	}

	@Override
	public void clear() {
		names.clear();
	}

	@Override
	public Iterator<String> iterator() {
		return names.iterator();
	}
}
