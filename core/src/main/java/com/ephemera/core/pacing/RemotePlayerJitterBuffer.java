package com.ephemera.core.pacing;

/**
 * Pure client-side, zero-extrapolation adaptive jitter buffer for {@code RemotePlayer} movement
 * and knockback continuity.
 *
 * <p>Vanilla Minecraft resets a fixed 3-tick interpolation counter on every incoming position packet
 * quantized to the local 50 ms client tick boundary. When 10 Hz movement packets (or off-cadence
 * {@code needsSync} knockback/jump packets) arrive near the client tick boundary with even +/-1 ms
 * of network or frame jitter, packets flip between tick N and tick N+1, creating ~2.5x velocity
 * jerk in both movement and leg animation.
 *
 * <p>This buffer stamps each packet at Netty arrival, recovers the server's 50 ms tick grid via a
 * slow PLL ({@code 0.08} gain, zero jitter pass-through), and samples continuously at
 * {@code nominalTickNs - D} where {@code D} adapts smoothly between 105 ms and 165 ms (matching or
 * beating vanilla's 3-4 tick lag, strictly clamped to the newest received packet with zero
 * extrapolation and instant pass-through for teleports &gt; 8 blocks).
 */
public final class RemotePlayerJitterBuffer {
	private static final int CAPACITY = 16;
	private static final int MASK = CAPACITY - 1;
	private static final long TICK_NS = 50_000_000L;
	private static final long SILENCE_RESET_NS = 400_000_000L;
	private static final double TELEPORT_DIST_SQ = 64.0; // > 8 blocks snaps via vanilla
	private static final long INITIAL_DELAY_NS = 115_000_000L;
	private static final long MIN_DELAY_NS = 105_000_000L;
	private static final long MAX_DELAY_NS = 165_000_000L;
	private static final long BASE_DELAY_NS = 100_000_000L; // 2 ticks (Player updateInterval = 2)
	private static final long DELAY_SLEW_PER_TICK_NS = 1_500_000L; // max +/-1.5 ms/tick delay change
	private static final long MAX_PHASE_PULL_NS = 25_000_000L;
	private static final long MAX_JITTER_SAMPLE_NS = 30_000_000L;

	private final long[] tsNs = new long[CAPACITY];
	private final double[] xs = new double[CAPACITY];
	private final double[] ys = new double[CAPACITY];
	private final double[] zs = new double[CAPACITY];
	private final float[] yRots = new float[CAPACITY];
	private final float[] xRots = new float[CAPACITY];

	private int head; // index of oldest entry
	private int count;
	private long lastArrivalNs;
	private long lastSmoothTsNs;
	private long ewmaJitterNs = 6_000_000L;
	private long currentDelayNs = INITIAL_DELAY_NS;
	private long lastSampleTsNs;
	private boolean hasSampled;
	private boolean active;
	private int settledTicks;

	private double sampledX;
	private double sampledY;
	private double sampledZ;
	private float sampledYRot;
	private float sampledXRot;

	public void reset() {
		head = 0;
		count = 0;
		lastArrivalNs = 0L;
		lastSmoothTsNs = 0L;
		ewmaJitterNs = 6_000_000L;
		currentDelayNs = INITIAL_DELAY_NS;
		lastSampleTsNs = 0L;
		hasSampled = false;
		active = false;
		settledTicks = 0;
	}

	public boolean isActive() {
		return active && count > 0;
	}

	public void deactivate() {
		active = false;
	}

	public long currentDelayNs() {
		return currentDelayNs;
	}

	public long ewmaJitterNs() {
		return ewmaJitterNs;
	}

	public double sampledX() {
		return sampledX;
	}

	public double sampledY() {
		return sampledY;
	}

	public double sampledZ() {
		return sampledZ;
	}

	public float sampledYRot() {
		return sampledYRot;
	}

	public float sampledXRot() {
		return sampledXRot;
	}

	/**
	 * Pushes a server movement/rotation update stamped at Netty arrival.
	 *
	 * @return {@code true} if buffered for smooth playback, or {@code false} if this jump exceeds
	 *         the teleport threshold and should snap immediately via vanilla.
	 */
	public boolean push(
		long arrivalNs,
		double x, double y, double z,
		float yRot, float xRot,
		double curX, double curY, double curZ,
		float curYRot, float curXRot
	) {
		if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
			|| !Float.isFinite(yRot) || !Float.isFinite(xRot)) {
			reset();
			return false;
		}
		if (count > 0) {
			int newest = (head + count - 1) & MASK;
			double dx = x - xs[newest];
			double dy = y - ys[newest];
			double dz = z - zs[newest];
			if (dx * dx + dy * dy + dz * dz > TELEPORT_DIST_SQ) {
				reset();
				return false;
			}
		} else {
			double dx = x - curX;
			double dy = y - curY;
			double dz = z - curZ;
			if (dx * dx + dy * dy + dz * dz > TELEPORT_DIST_SQ) {
				reset();
				return false;
			}
		}

		if (count == 0 || (arrivalNs - lastArrivalNs) > SILENCE_RESET_NS || arrivalNs < lastArrivalNs) {
			head = 0;
			count = 0;
			hasSampled = false;
			settledTicks = 0;
			// Seed resting position 2 ticks before the first movement packet so motion starts
			// smoothly from the entity's current position with zero initial snap.
			append(arrivalNs - BASE_DELAY_NS, curX, curY, curZ, curYRot, curXRot);
			append(arrivalNs, x, y, z, yRot, xRot);
			lastArrivalNs = arrivalNs;
			lastSmoothTsNs = arrivalNs;
			active = true;
			return true;
		}

		double gridDeltaMs = (arrivalNs - lastSmoothTsNs) * 1.0e-6;
		long ticksElapsed = Math.max(0L, Math.round(gridDeltaMs / 50.0));
		if (ticksElapsed == 0L) {
			// Same server tick duplicate/correction: update newest sample in-place.
			int newest = (head + count - 1) & MASK;
			xs[newest] = x;
			ys[newest] = y;
			zs[newest] = z;
			yRots[newest] = yRot;
			xRots[newest] = xRot;
			lastArrivalNs = arrivalNs;
			settledTicks = 0;
			active = true;
			return true;
		}

		long predNs = lastSmoothTsNs + ticksElapsed * TICK_NS;
		long errNs = arrivalNs - predNs;
		long clampedErr = Math.max(-MAX_PHASE_PULL_NS, Math.min(MAX_PHASE_PULL_NS, errNs));
		long smoothTsNs = predNs + Math.round(0.08 * (double) clampedErr);
		if (smoothTsNs <= lastSmoothTsNs) {
			smoothTsNs = lastSmoothTsNs + 1_000_000L;
		}
		long absErr = Math.min(Math.abs(errNs), MAX_JITTER_SAMPLE_NS);
		ewmaJitterNs = (ewmaJitterNs * 15L + absErr) >>> 4;

		append(smoothTsNs, x, y, z, yRot, xRot);
		lastArrivalNs = arrivalNs;
		lastSmoothTsNs = smoothTsNs;
		settledTicks = 0;
		active = true;
		return true;
	}

	/**
	 * Samples the jitter buffer at the current nominal client tick timestamp.
	 *
	 * @return {@code true} if interpolation should stay active for subsequent ticks, or
	 *         {@code false} once playback has cleanly settled at the newest received packet.
	 */
	public boolean sample(long tickNowNs) {
		if (count <= 0) {
			active = false;
			return false;
		}
		long targetDelayNs = Math.max(MIN_DELAY_NS, Math.min(MAX_DELAY_NS, BASE_DELAY_NS + ((ewmaJitterNs * 5L) >> 1)));
		if (targetDelayNs > currentDelayNs) {
			currentDelayNs = Math.min(targetDelayNs, currentDelayNs + DELAY_SLEW_PER_TICK_NS);
		} else if (targetDelayNs < currentDelayNs) {
			currentDelayNs = Math.max(targetDelayNs, currentDelayNs - DELAY_SLEW_PER_TICK_NS);
		}

		long sampleTs = tickNowNs - currentDelayNs;
		if (hasSampled && sampleTs < lastSampleTsNs) {
			// Delay slewing must never step an opponent backwards in time.
			sampleTs = lastSampleTsNs;
		}
		lastSampleTsNs = sampleTs;
		hasSampled = true;

		// Drop obsolete entries strictly older than the left bracket.
		while (count >= 2 && tsNs[(head + 1) & MASK] <= sampleTs) {
			head = (head + 1) & MASK;
			count--;
		}

		int first = head;
		int last = (head + count - 1) & MASK;
		if (count == 1 || sampleTs <= tsNs[first]) {
			setOutput(first);
			if (sampleTs >= tsNs[last]) {
				if (++settledTicks >= 2) {
					return false;
				}
			} else {
				settledTicks = 0;
			}
			return true;
		}
		if (sampleTs >= tsNs[last]) {
			// Zero forward extrapolation: clamp strictly at newest server-received snapshot.
			setOutput(last);
			return ++settledTicks < 2;
		}

		int next = (first + 1) & MASK;
		long t0 = tsNs[first];
		long t1 = tsNs[next];
		long span = t1 - t0;
		if (span <= 0L) {
			setOutput(next);
			settledTicks = 0;
			return true;
		}
		double alpha = (double) (sampleTs - t0) / (double) span;
		sampledX = xs[first] + (xs[next] - xs[first]) * alpha;
		sampledY = ys[first] + (ys[next] - ys[first]) * alpha;
		sampledZ = zs[first] + (zs[next] - zs[first]) * alpha;
		sampledYRot = (float) (yRots[first] + wrapDegrees(yRots[next] - yRots[first]) * alpha);
		sampledXRot = (float) (xRots[first] + (xRots[next] - xRots[first]) * alpha);
		settledTicks = 0;
		return true;
	}

	private void append(long timestampNs, double x, double y, double z, float yRot, float xRot) {
		int idx;
		if (count < CAPACITY) {
			idx = (head + count) & MASK;
			count++;
		} else {
			idx = head;
			head = (head + 1) & MASK;
		}
		tsNs[idx] = timestampNs;
		xs[idx] = x;
		ys[idx] = y;
		zs[idx] = z;
		yRots[idx] = yRot;
		xRots[idx] = xRot;
	}

	private void setOutput(int idx) {
		sampledX = xs[idx];
		sampledY = ys[idx];
		sampledZ = zs[idx];
		sampledYRot = yRots[idx];
		sampledXRot = xRots[idx];
	}

	private static double wrapDegrees(double deg) {
		double d = deg % 360.0;
		if (d >= 180.0) {
			d -= 360.0;
		}
		if (d < -180.0) {
			d += 360.0;
		}
		return d;
	}
}
