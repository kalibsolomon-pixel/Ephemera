package com.ephemera.core.gui;

import java.util.Arrays;

/** Adjacent, independently bounded atlas slots that can share a clear and a draw. */
public final class AtlasRow<T> {
	@FunctionalInterface
	public interface Drawer<T> {
		void draw(int x, int y, AtlasRow<T> row);
	}

	private final Drawer<T> drawer;
	private final Object[] items;
	private int x, y, size;

	public AtlasRow(Drawer<T> drawer) {
		this(8, drawer);
	}

	public AtlasRow(int capacity, Drawer<T> drawer) {
		if (capacity <= 0) {
			throw new IllegalArgumentException("capacity must be positive");
		}
		this.items = new Object[capacity];
		this.drawer = drawer;
	}

	public static boolean fits(double minX, double minY, double maxX, double maxY) {
		return minX >= -0.5 && minY >= -0.5 && maxX <= 0.5 && maxY <= 0.5
			&& minX < maxX && minY < maxY;
	}

	public void add(int column, int row, T item) {
		if (size != 0 && (size == items.length || column != x + size || row != y)) flush();
		if (size == 0) {
			x = column;
			y = row;
		}
		items[size++] = item;
	}

	/** True when no slots are currently queued in this row. */
	public boolean isEmpty() {
		return size == 0;
	}

	/** Outside a batch the atlas still draws one slot with its normal scissor. */
	public int width() {
		return Math.max(1, size);
	}

	@SuppressWarnings("unchecked")
	public T item(int index) {
		return (T) items[index];
	}

	public void flush() {
		if (size == 0) return;
		try {
			drawer.draw(x, y, this);
		} finally {
			Arrays.fill(items, 0, size, null);
			size = 0;
		}
	}
}
