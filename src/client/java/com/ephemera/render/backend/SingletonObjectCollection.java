package com.ephemera.render.backend;

import com.mojang.blaze3d.systems.RenderSystem;
import it.unimi.dsi.fastutil.ints.Int2ObjectAVLTreeMap;
import it.unimi.dsi.fastutil.objects.AbstractObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import java.util.NoSuchElementException;

/**
 * Render-thread 4-slot reusable 1-element {@link ObjectCollection} + {@link ObjectIterator} for
 * iterating {@link Int2ObjectAVLTreeMap#values()} when empty or single-entry (99%+ of frames in
 * {@code FeatureRenderDispatcher$PreparedFrame.executeOpaque/executeTranslucent/executeTranslucentAfterTerrain}).
 * Clears the element reference immediately in {@link #next()} so nothing is ever retained past
 * the loop body, and falls back to vanilla {@code map.values()} for multi-order maps or off-thread calls.
 */
public final class SingletonObjectCollection<T> extends AbstractObjectCollection<T> implements ObjectIterator<T> {
	private static final int RING_SIZE = 4;
	@SuppressWarnings("unchecked")
	private static final SingletonObjectCollection<Object>[] RING = new SingletonObjectCollection[RING_SIZE];
	private static int cursor;

	private T value;
	private boolean hasNext;

	private SingletonObjectCollection() {}

	@SuppressWarnings("unchecked")
	public static <T> ObjectCollection<T> values(Int2ObjectAVLTreeMap<T> map) {
		int size = map.size();
		if (size == 0) {
			return ObjectLists.emptyList();
		}
		if (size == 1 && RenderSystem.isOnRenderThread()) {
			T single = map.get(map.firstIntKey());
			int slot = cursor++ & (RING_SIZE - 1);
			SingletonObjectCollection<Object> box = RING[slot];
			if (box == null) {
				box = new SingletonObjectCollection<>();
				RING[slot] = box;
			}
			box.reset(single);
			return (ObjectCollection<T>) box;
		}
		return map.values();
	}

	/** Unit-test helper bypassing {@code RenderSystem.isOnRenderThread()}. */
	@SuppressWarnings("unchecked")
	static <T> ObjectCollection<T> valuesForTest(Int2ObjectAVLTreeMap<T> map) {
		int size = map.size();
		if (size == 0) {
			return ObjectLists.emptyList();
		}
		if (size == 1) {
			T single = map.get(map.firstIntKey());
			int slot = cursor++ & (RING_SIZE - 1);
			SingletonObjectCollection<Object> box = RING[slot];
			if (box == null) {
				box = new SingletonObjectCollection<>();
				RING[slot] = box;
			}
			box.reset(single);
			return (ObjectCollection<T>) box;
		}
		return map.values();
	}

	private void reset(T value) {
		this.value = value;
		this.hasNext = true;
	}

	@Override
	public ObjectIterator<T> iterator() {
		return this;
	}

	@Override
	public int size() {
		return this.hasNext ? 1 : 0;
	}

	@Override
	public boolean hasNext() {
		return this.hasNext;
	}

	@Override
	public T next() {
		if (!this.hasNext) {
			throw new NoSuchElementException();
		}
		T v = this.value;
		this.value = null;
		this.hasNext = false;
		return v;
	}
}
