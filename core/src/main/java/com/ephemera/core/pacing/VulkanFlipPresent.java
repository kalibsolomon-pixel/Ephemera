package com.ephemera.core.pacing;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.IntUnaryOperator;

/** One D3D copy and signal per Vulkan frame. Retry only Present on the same back buffer. */
public final class VulkanFlipPresent {
	static final int DO_NOT_WAIT = 0x8;
	public static final int STILL_DRAWING = 0x887A000A;
	public static final long BUDGET_NS = 100_000_000L;
	public static final long SPIN_NS = 2_000_000L;

	private VulkanFlipPresent() {}

	public record SlowPresent(long seq, long firstNs, long flushNs, int retries, long longestCallNs, long totalNs) {}

	/** Worker-owned. Only publish an immutable sample for unusually slow presents. */
	public static final class Timing {
		private long first, flush, longest;
		private int retries;

		public int retries() { return retries; }

		public SlowPresent snapshot(long seq, long elapsed) {
			if (elapsed < 2_000_000L) return null;
			return new SlowPresent(seq, first < 0 ? elapsed : first, flush, retries,
				first < 0 ? elapsed : longest, elapsed);
		}
	}

	public static int present(int flags, IntUnaryOperator present, Runnable flush, AtomicBoolean stop,
			LongSupplier clock, Runnable backoff) {
		return present(flags, present, flush, stop, clock, backoff, new Timing(), clock.getAsLong());
	}

	public static int present(int flags, IntUnaryOperator present, Runnable flush, AtomicBoolean stop,
			LongSupplier clock, Runnable backoff, Timing timing, long start) {
		return present(flags, present, flush, stop, clock, backoff, timing, start, false);
	}

	public static int present(int flags, IntUnaryOperator present, Runnable flush, AtomicBoolean stop,
			LongSupplier clock, Runnable backoff, Timing timing, long start, boolean adaptiveRetry) {
		timing.first = -1;
		timing.flush = timing.longest = 0;
		timing.retries = 0;
		int result = present.applyAsInt(flags | DO_NOT_WAIT);
		if (result != STILL_DRAWING || stop.get()) return result;
		long busy = clock.getAsLong();
		timing.first = timing.longest = busy - start;
		// A rejected Present need not flush a preceding CopyResource/Signal.
		flush.run();
		timing.flush = clock.getAsLong() - busy;
		while (!stop.get()) {
			long elapsed = clock.getAsLong() - start;
			if (elapsed >= BUDGET_NS) break;
			// Keep short bursts responsive. Space repeated driver calls only during
			// sustained backpressure and leave the existing timer phase alone.
			long until = elapsed;
			if (adaptiveRetry && timing.retries >= 8 && elapsed >= 64_000L && elapsed < SPIN_NS) {
				until = Math.min(SPIN_NS, elapsed + (elapsed < 256_000L ? 8_000L : 16_000L));
			}
			long attempt;
			do {
				backoff.run();
				attempt = clock.getAsLong();
			} while (attempt - start < until && !stop.get());
			if (stop.get() || attempt - start >= BUDGET_NS) break;
			result = present.applyAsInt(flags | DO_NOT_WAIT);
			timing.retries++;
			timing.longest = Math.max(timing.longest, clock.getAsLong() - attempt);
			if (result != STILL_DRAWING) break;
		}
		return result;
	}
}
