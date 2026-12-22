package com.ephemera.core.terrain;

import java.util.Arrays;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** The owning dispatcher serializes access. Ties survive arbitrary swap removals. */
public final class SectionTaskQueue<T> {
	private T[] tasks;
	private int[] ox, oy, oz;
	private byte[] flags;
	private long[] sectionNode, enqueuedNs, sequence;
	private long next;
	private int size, quota = 2;

	public SectionTaskQueue(T[] initial) {
		tasks = initial;
		int n = initial.length;
		ox = new int[n]; oy = new int[n]; oz = new int[n];
		flags = new byte[n];
		sectionNode = new long[n]; enqueuedNs = new long[n]; sequence = new long[n];
	}

	public void add(T task, int x, int y, int z, long section, boolean recompile, long now) {
		if (size == tasks.length) {
			int n = Math.max(16, size * 2);
			tasks = Arrays.copyOf(tasks, n);
			ox = Arrays.copyOf(ox, n); oy = Arrays.copyOf(oy, n); oz = Arrays.copyOf(oz, n);
			flags = Arrays.copyOf(flags, n);
			sectionNode = Arrays.copyOf(sectionNode, n);
			enqueuedNs = Arrays.copyOf(enqueuedNs, n); sequence = Arrays.copyOf(sequence, n);
		}
		tasks[size] = task;
		ox[size] = x; oy[size] = y; oz[size] = z;
		flags[size] = (byte) (recompile ? 1 : 0);
		sectionNode[size] = section; enqueuedNs[size] = now; sequence[size++] = next++;
	}

	public T poll(UploadPriority priority, Predicate<T> cancelled) {
		int fresh = -1, redo = -1;
		double fs = Double.POSITIVE_INFINITY, rs = Double.POSITIVE_INFINITY;
		for (int i = 0; i < size;) {
			if (cancelled.test(tasks[i])) {
				remove(i);
				continue;
			}
			double score = priority.score(sectionNode[i], ox[i] + 8, oy[i] + 8, oz[i] + 8, enqueuedNs[i]);
			if (flags[i] == 0) {
				if (fresh < 0 || score < fs || (score == fs && sequence[i] < sequence[fresh])) {
					fs = score;
					fresh = i;
				}
			} else if (redo < 0 || score < rs || (score == rs && sequence[i] < sequence[redo])) {
				rs = score;
				redo = i;
			}
			i++;
		}
		if (redo >= 0 && (fresh < 0 || (quota > 0 && rs < fs))) {
			if (quota > 0) quota--;
			return remove(redo);
		}
		if (fresh < 0) return null;
		quota = 2;
		return remove(fresh);
	}

	private T remove(int i) {
		T task = tasks[i];
		int last = --size;
		tasks[i] = tasks[last];
		tasks[last] = null;
		ox[i] = ox[last]; oy[i] = oy[last]; oz[i] = oz[last];
		flags[i] = flags[last];
		sectionNode[i] = sectionNode[last]; enqueuedNs[i] = enqueuedNs[last]; sequence[i] = sequence[last];
		return task;
	}

	public int size() { return size; }

	public void clear(Consumer<T> cancel) {
		while (size > 0) cancel.accept(remove(size - 1));
		quota = 2;
	}
}
