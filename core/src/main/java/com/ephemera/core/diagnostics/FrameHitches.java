package com.ephemera.core.diagnostics;

/** Gameplay frames longer than 1.5 periods at the slower of the cap and display rate. */
public final class FrameHitches {
	private static final long WINDOW_NS = 10_000_000_000L;
	// Even at 1,000 Hz, fewer than 6,667 intervals longer than 1.5 ms fit in ten seconds.
	private static final int CAPACITY = 8192;
	private final long[] ends = new long[CAPACITY];
	private final float[] durations = new float[CAPACITY];
	private final boolean[] collections = new boolean[CAPACITY];
	private long previousNs;
	private long previousGc;
	private int rate;
	private int head;
	private int size;
	private boolean continuous;
	private boolean measured;
	private Timeline timeline;

	public record Snapshot(int rate, int count, int withGc, float worstMs) {}

	/** A background cycle can finish on an unrelated frame long after the last pause. */
	public static boolean isConcurrentCycle(String name) {
		return name.equals("G1 Concurrent GC") || name.equals("Shenandoah Cycles")
			|| (name.startsWith("ZGC ") && name.endsWith(" Cycles"));
	}

	/** One immutable view of the last ten seconds, in 200 ms bins from oldest to newest. */
	public static final class Timeline {
		public static final int BINS = 50;
		private final float[] gcPeak = new float[BINS];
		private final float[] otherPeak = new float[BINS];
		private final int[] count = new int[BINS];
		private final int[] withGc = new int[BINS];
		private float maxMs;

		private Timeline(FrameHitches source) {
			for (int j = 0; j < source.size; j++) {
				int i = (source.head + j) % CAPACITY;
				long ageNs = source.previousNs - source.ends[i];
				int bin = BINS - 1 - (int) (ageNs / (WINDOW_NS / BINS));
				count[bin]++;
				if (source.collections[i]) withGc[bin]++;
				float[] group = source.collections[i] ? gcPeak : otherPeak;
				group[bin] = Math.max(group[bin], source.durations[i]);
				maxMs = Math.max(maxMs, source.durations[i]);
			}
		}

		public int count(int bin) { return count[bin]; }
		public int withGc(int bin) { return withGc[bin]; }
		public float gcPeakMs(int bin) { return gcPeak[bin]; }
		public float otherPeakMs(int bin) { return otherPeak[bin]; }
		public float peakMs(int bin) { return Math.max(gcPeak[bin], otherPeak[bin]); }
		public float maxMs() { return maxMs; }
	}

	/** Build only on inspection. Menu frames suspend recording and reuse this view. */
	public Timeline timeline() {
		if (!measured) return null;
		if (timeline == null) timeline = new Timeline(this);
		return timeline;
	}

	public void reset() {
		timeline = null;
		rate = head = size = 0;
		measured = continuous = false;
	}

	/** Freeze the last gameplay result while inspecting it in a menu. */
	public void suspend() {
		continuous = false;
	}

	public void frame(long nowNs, int targetFps, int refreshHz, long gcCount) {
		timeline = null;
		int fps = targetFps > 0 && refreshHz > 0 ? Math.min(targetFps, refreshHz) : Math.max(targetFps, refreshHz);
		if (fps <= 0 || fps > 1000) {
			reset();
			return;
		}
		long elapsed = nowNs - previousNs;
		if (fps != rate || elapsed < 0) reset();
		while (size > 0 && nowNs - ends[head] >= WINDOW_NS) {
			head = (head + 1) % CAPACITY;
			size--;
		}
		if (continuous && elapsed > 0 && elapsed <= FrameMetrics.MAX_PLAUSIBLE_DT_NS) {
			measured = true;
			if (elapsed * fps > 1_500_000_000L) {
				int i = (head + size++) % CAPACITY;
				ends[i] = nowNs;
				durations[i] = elapsed / 1_000_000f;
				collections[i] = previousGc >= 0 && gcCount > previousGc;
			}
		}
		rate = fps;
		previousGc = gcCount;
		previousNs = nowNs;
		continuous = true;
	}

	public Snapshot snapshot() {
		if (!measured) return null;
		int overlaps = 0;
		float peak = 0;
		for (int j = 0; j < size; j++) {
			int i = (head + j) % CAPACITY;
			if (collections[i]) overlaps++;
			peak = Math.max(peak, durations[i]);
		}
		return new Snapshot(rate, size, previousGc < 0 ? -1 : overlaps, peak);
	}
}
