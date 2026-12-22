package com.ephemera.core.visuals;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;

/** Keeps light discovery on its configured cadence while sampling active fades every frame. */
public final class DynamicLightFades {
	private static final int MAX_TRACKED = 512;

	private static final class Scan {
		final Int2IntOpenHashMap indices = new Int2IntOpenHashMap(64);
		final float[] from = new float[MAX_TRACKED];
		final float[] to = new float[MAX_TRACKED];
	}

	private Scan previous = new Scan();
	private Scan current = new Scan();
	private final int[] slots;
	private final int[] transitions;
	private int count;
	private boolean changing;
	private float scanSeconds;

	public DynamicLightFades(int capacity) {
		slots = new int[capacity];
		transitions = new int[capacity];
	}

	public void clear() {
		previous.indices.clear();
		current.indices.clear();
		count = 0;
		changing = false;
	}

	public void beginScan(float secondsSinceScan) {
		Scan swap = previous;
		previous = current;
		current = swap;
		current.indices.clear();
		count = 0;
		changing = false;
		scanSeconds = secondsSinceScan;
	}

	/** Return the maximum reach needed during this transition. Zero means no light. */
	public float track(int id, int target) {
		target = Math.clamp(target, 0, DynamicLightGrid.MAX_LEVEL);
		int old = previous.indices.isEmpty() ? -1 : previous.indices.getOrDefault(id, -1);
		if (old < 0 && target == 0) return 0;
		int existing = current.indices.getOrDefault(id, -1);
		int index = existing >= 0 ? existing : current.indices.size();
		if (index >= MAX_TRACKED) return target;
		// Evaluate the old target up to discovery time. A new target must never
		// retroactively brighten or darken the whole preceding scan interval.
		float from = 0;
		if (scanSeconds >= 0.5f) {
			from = target;
		} else if (old >= 0) {
			from = HeldWorldLightMath.smoothLevel(previous.from[old], previous.to[old], scanSeconds);
		}
		if (from == 0 && target == 0) return 0;
		if (existing < 0) {
			current.indices.put(id, index);
		}
		current.from[index] = from;
		current.to[index] = target;
		changing |= from != target;
		return Math.max(from, target);
	}

	/** Bind after distance prioritization, which can reuse slots as the scan runs. */
	public void bind(DynamicLightGrid grid, int[] ids) {
		count = 0;
		if (!changing) return;
		for (int slot = 0; slot < grid.size(); slot++) {
			int index = current.indices.getOrDefault(ids[slot], -1);
			if (index < 0 || current.from[index] == current.to[index]) continue;
			slots[count] = slot;
			transitions[count++] = index;
			grid.updateLevel(slot, current.from[index]);
		}
	}

	public void sample(DynamicLightGrid grid, float secondsSinceScan) {
		if (count == 0) return;
		float factor = HeldWorldLightMath.fadeFactor(secondsSinceScan);
		for (int i = count - 1; i >= 0; i--) {
			int index = transitions[i];
			float target = current.to[index];
			float level = HeldWorldLightMath.blendLevel(current.from[index], target, factor);
			grid.updateLevel(slots[i], level);
			if (level == target) {
				slots[i] = slots[--count];
				transitions[i] = transitions[count];
			}
		}
	}
}
