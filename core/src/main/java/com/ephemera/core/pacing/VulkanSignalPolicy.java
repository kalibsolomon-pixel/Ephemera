package com.ephemera.core.pacing;

/** Worker-local recovery for clusters of slow D3D11 Signal calls on the Vulkan presenter. */
public final class VulkanSignalPolicy {
	private static final long SLOW_NS = 5_000_000L;
	private static final long WINDOW_NS = 5_000_000_000L;
	private static final long RECOVERY_NS = 2_000_000_000L;
	private long firstSlow, recoveryStart;
	private boolean seenSlow, recovering;

	/** Observations during recovery cannot keep extending the trial. */
	public boolean record(long now, long elapsed) {
		if (elapsed < SLOW_NS || inRecovery(now)) return false;
		if (!seenSlow || now - firstSlow > WINDOW_NS) {
			firstSlow = now;
			seenSlow = true;
			return false;
		}
		seenSlow = false;
		recoveryStart = now;
		recovering = true;
		return true;
	}

	private boolean inRecovery(long now) {
		if (recovering && now - recoveryStart >= RECOVERY_NS) recovering = false;
		return recovering;
	}

	/** Never delay an idle tail. The next even sequence always signals, including on expiry. */
	public boolean pair(long seq, long enqueued, long now) {
		return (seq & 1L) != 0 && enqueued > seq && inRecovery(now);
	}
}
