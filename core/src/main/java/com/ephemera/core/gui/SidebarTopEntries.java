package com.ephemera.core.gui;

import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;

/** Stable bounded insertion into caller-owned scratch. Equal entries follow earlier arrivals. */
public final class SidebarTopEntries {
	public static final int LIMIT = 15;

	private SidebarTopEntries() {}

	public static <T> int select(List<T> entries, Predicate<? super T> visible, Comparator<? super T> order, T[] top) {
		int size = 0;
		for (int i = 0, n = entries.size(); i < n; i++) {
			T entry = entries.get(i);
			if (!visible.test(entry)) continue;
			if (size == LIMIT && order.compare(entry, top[LIMIT - 1]) >= 0) continue;
			int pos = Math.min(size, LIMIT - 1);
			while (pos > 0 && order.compare(entry, top[pos - 1]) < 0) {
				top[pos] = top[pos - 1];
				pos--;
			}
			top[pos] = entry;
			if (size < LIMIT) size++;
		}
		return size;
	}
}
