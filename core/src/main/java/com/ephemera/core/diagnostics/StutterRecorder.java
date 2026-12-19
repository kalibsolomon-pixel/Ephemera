package com.ephemera.core.diagnostics;

import java.util.ArrayList;
import java.util.List;

/** Render-thread history. Only long frames need storage. No world, player or input content is retained. */
public final class StutterRecorder {
	public static final long WINDOW_NS = 30_000_000_000L;
	// At most 20,000 intervals longer than 1.5 ms fit in the active window.
	private static final int CAPACITY = 20_000;
	private final long[] ends = new long[CAPACITY];
	private final float[] frames = new float[CAPACITY], packets = new float[CAPACITY], terrain = new float[CAPACITY];
	private final float[] waits = new float[CAPACITY], pipelines = new float[CAPACITY], input = new float[CAPACITY];
	private final boolean[] gc = new boolean[CAPACITY];
	private int head, size;
	private long activeNs, previousNs, previousGc;
	private boolean continuous;

	public record Hitch(float agoSeconds, float frameMs, boolean gc, float packetMs, float terrainMs,
						float acquireMs, float pipelineMs, float inputAgeMs) {}
	public record Capture(float seconds, int count, List<Hitch> worst) {}

	public void suspend() {
		continuous = false;
	}

	public void frame(long now, int rate, long collections, long packetNs, long terrainNs,
					  long acquireNs, long pipelineNs, long mouseNs) {
		long elapsed = now - previousNs;
		boolean collected = previousGc >= 0 && collections > previousGc;
		boolean validMouse = mouseNs > previousNs && mouseNs <= now && mouseNs != 0;
		previousGc = collections;
		previousNs = now;
		boolean valid = continuous && elapsed > 0 && elapsed <= FrameMetrics.MAX_PLAUSIBLE_DT_NS;
		continuous = true;
		if (!valid) return;
		activeNs += elapsed;
		while (size > 0 && activeNs - ends[head] >= WINDOW_NS) {
			head = (head + 1) % CAPACITY;
			size--;
		}
		int hz = rate <= 0 ? 60 : Math.min(rate, 1000);
		if (elapsed * hz <= 1_500_000_000L) return;
		int i = (head + size++) % CAPACITY;
		ends[i] = activeNs;
		frames[i] = elapsed / 1e6f;
		gc[i] = collected;
		packets[i] = packetNs / 1e6f;
		terrain[i] = terrainNs / 1e6f;
		waits[i] = acquireNs / 1e6f;
		pipelines[i] = pipelineNs / 1e6f;
		input[i] = validMouse ? (now - mouseNs) / 1e6f : -1;
	}

	/** Called on demand only. A pinned capture remains immutable while the ring continues recording. */
	public Capture capture() {
		int[] top = new int[5];
		int n = 0;
		for (int j = 0; j < size; j++) {
			int i = (head + j) % CAPACITY;
			int k = n;
			while (k > 0 && frames[i] >= frames[top[k - 1]]) k--;
			if (k >= top.length) continue;
			if (n < top.length) n++;
			System.arraycopy(top, k, top, k + 1, n - k - 1);
			top[k] = i;
		}
		var result = new ArrayList<Hitch>(n);
		for (int k = 0; k < n; k++) {
			int i = top[k];
			result.add(new Hitch((activeNs - ends[i]) / 1e9f, frames[i], gc[i], packets[i],
				terrain[i], waits[i], pipelines[i], input[i]));
		}
		return new Capture(Math.min(activeNs, WINDOW_NS) / 1e9f, size, List.copyOf(result));
	}
}
