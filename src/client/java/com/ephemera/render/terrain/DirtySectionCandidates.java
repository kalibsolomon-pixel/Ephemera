package com.ephemera.render.terrain;

import com.ephemera.core.terrain.RotatingGridMath;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;

/** Render-thread snapshot of the ordered dirty subset, scoped to one section tracker. */
public final class DirtySectionCandidates<T> {
	private final ObjectArrayList<T> candidates = new ObjectArrayList<>();
	private Object[] elements;
	private int size;
	private RotatingGridMath.WindowState window;
	private long visibleEpoch, dirtyEpoch;

	public void invalidate() {
		if (elements == null) return;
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
