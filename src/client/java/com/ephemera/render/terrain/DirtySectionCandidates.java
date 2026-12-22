package com.ephemera.render.terrain;

import com.ephemera.core.terrain.RotatingGridMath;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.function.ToIntFunction;

/** Render-thread snapshot of the ordered dirty subset, scoped to one section tracker. */
public final class DirtySectionCandidates<T> {
	private final ObjectArrayList<T> candidates = new ObjectArrayList<>();
	private final ToIntFunction<T> slot;
	private long[] pendingClears;
	private Object[] elements;
	private int size;
	private RotatingGridMath.WindowState window;
	private long visibleEpoch, dirtyEpoch;

	public DirtySectionCandidates(ToIntFunction<T> slot) {
		this.slot = slot;
	}

	/** Coalesce a frame's clears. New dirty slots still invalidate the entire snapshot. */
	public void cleared(long[] dirtyBits) {
		if (elements != null) pendingClears = dirtyBits;
	}

	public void invalidate() {
		if (elements == null) return;
		pendingClears = null;
		elements = null;
		window = null;
		candidates.clear();
	}

	/** The caller supplies an empty output list. A missing visibility hook cannot authorize reuse. */
	public boolean restore(Object[] elements, int size, RotatingGridMath.WindowState window,
						   long visibleEpoch, long dirtyEpoch, ObjectArrayList<T> out) {
		if (this.elements == null || this.elements != elements || this.size != size || this.window != window
				|| this.visibleEpoch != visibleEpoch || this.dirtyEpoch != dirtyEpoch) {
			invalidate();
			return false;
		}
		if (pendingClears != null) {
			int kept = 0;
			for (int i = 0, n = candidates.size(); i < n; i++) {
				T candidate = candidates.get(i);
				int index = slot.applyAsInt(candidate);
				if ((pendingClears[index >>> 6] & (1L << index)) == 0) continue;
				if (i != kept) candidates.set(kept, candidate);
				kept++;
			}
			candidates.size(kept);
			pendingClears = null;
		}
		out.addElements(0, candidates.elements(), 0, candidates.size());
		return true;
	}

	public void save(Object[] elements, int size, RotatingGridMath.WindowState window,
					 long visibleEpoch, long dirtyEpoch, ObjectArrayList<T> out) {
		invalidate();
		if (elements == null || visibleEpoch == 0 || out.isEmpty()) return;
		candidates.addElements(0, out.elements(), 0, out.size());
		this.elements = elements;
		this.size = size;
		this.window = window;
		this.visibleEpoch = visibleEpoch;
		this.dirtyEpoch = dirtyEpoch;
	}
}
