package com.ephemera.core.diagnostics;

import java.util.Arrays;

/** Render-thread aggregates. No keys, pointer coordinates or per-event objects. */
public final class InputTiming {
	private final Window mouse = new Window(), tick = new Window(), poll = new Window();
	private final long[] scratch = new long[600];
	private long lateFrames, motionFrames, polls, keys;
	private boolean polling;

	public void reset() {
		mouse.count = tick.count = poll.count = 0;
		mouse.next = tick.next = poll.next = 0;
		lateFrames = motionFrames = polls = keys = 0;
		polling = false;
	}

	/** Both timestamps must come from the same clock. Sample only frames with new motion. */
	public void motion(long eventNs, long sampleNs, boolean late) {
		long age = sampleNs - eventNs;
		if (eventNs == 0 || age < 0 || age > 1_000_000_000L) return;
		mouse.add(age);
		motionFrames++;
		if (late) lateFrames++;
	}

	public void beforeTick(long gapNs, boolean refresh) {
		if (gapNs >= 0) tick.add(gapNs);
		polling = refresh;
	}

	public void keyEvent() {
		if (polling) keys++;
	}

	public void endPoll(long elapsedNs) {
		if (!polling) return;
		polling = false;
		polls++;
		poll.add(elapsedNs);
	}

	public record Snapshot(double mouseAgeMs, double tickGapMs, double pollCostMs,
						   long motionFrames, long lateFrames, long polls, long keyEvents) {}

	public Snapshot snapshot() {
		return new Snapshot(mouse.p95(scratch), tick.p95(scratch), poll.p95(scratch),
			motionFrames, lateFrames, polls, keys);
	}

	private static final class Window {
		private final long[] samples = new long[600];
		private int count, next;

		void add(long ns) {
			samples[next] = ns;
			next = (next + 1) % samples.length;
			count = Math.min(samples.length, count + 1);
		}

		double p95(long[] scratch) {
			if (count == 0) return Double.NaN;
			System.arraycopy(samples, 0, scratch, 0, count);
			Arrays.sort(scratch, 0, count);
			return scratch[(int) Math.ceil(count * 0.95) - 1] / 1e6;
		}
	}
}
