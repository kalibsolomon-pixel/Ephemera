package com.ephemera.core.pacing;

/**
 * Pure-Java runtime detector for hardware VSync effectiveness.
 *
 * <p>When the user enables VSync in Minecraft, the frame pacer normally yields to the GPU/WSI
 * presentation queue so software sleeps never phase-lock into missed VBlanks. However, if the
 * graphics driver overrides VSync off (e.g. "Wait for Vertical Refresh: Always Off" / Enhanced
 * Sync) or a WSI present mode fails to block on VBlank, yielding to VSync would silently disengage
 * both VSync and any FPS cap {@code >= monitorRefreshRate}.
 *
 * <p>This monitor detects sustained presentation well above the display's refresh rate (far beyond
 * any 3-4 image swapchain warmup burst) so Ephemera can engage its software pacer as a safety net,
 * and automatically yields back to hardware VSync if the swapchain reconfigures or blocking
 * VBlank presents resume.
 */
public final class VsyncEffectivenessMonitor {
	/** Consecutive frames faster than 70% of display period (~1.43x refresh) required to trip. */
	static final int FAST_STREAK_TRIGGER = 24;
	/** Consecutive blocking presents (>= 45% of display period) required to resume trusting VSync. */
	static final int RESYNC_STREAK_TRIGGER = 8;
	/** Periodic re-probe interval (15 s) so silently recovered hardware VSync can reclaim control. */
	static final long REPROBE_INTERVAL_NS = 15_000_000_000L;

	private boolean bypassed;
	private long bypassedSinceNs;
	private int fastStreak;
	private int blockingStreak;
	private long lastFrameNs;
	private int lastRefreshHz;

	public void reset() {
		bypassed = false;
		bypassedSinceNs = 0L;
		fastStreak = 0;
		blockingStreak = 0;
		lastFrameNs = 0L;
		lastRefreshHz = 0;
	}

	/**
	 * Records a frame head while VSync is requested.
	 *
	 * @param nowNs         monotonic timestamp in nanoseconds
	 * @param refreshHz     active monitor refresh rate in Hz
	 * @param softwarePaced true when a software frame pacer intentionally throttled the previous frame
	 * @return {@code true} if hardware VSync appears bypassed and software pacing should take over
	 */
	public boolean observeVsyncFrame(long nowNs, int refreshHz, boolean softwarePaced) {
		if (refreshHz <= 0) {
			return bypassed;
		}
		if (refreshHz != lastRefreshHz) {
			reset();
			lastRefreshHz = refreshHz;
			lastFrameNs = nowNs;
			return false;
		}
		if (bypassed && bypassedSinceNs != 0L && (nowNs - bypassedSinceNs) >= REPROBE_INTERVAL_NS) {
			// Periodically release bypass so hardware VSync that silently resumed (e.g. after
			// exiting an overlay or on Vulkan async present where present() does not block the
			// render thread) can reclaim cadence; if still bypassed, FAST_STREAK_TRIGGER re-trips.
			bypassed = false;
			bypassedSinceNs = 0L;
			fastStreak = 0;
			blockingStreak = 0;
			lastFrameNs = nowNs;
			return false;
		}
		if (softwarePaced) {
			lastFrameNs = nowNs;
			return bypassed;
		}
		long prev = lastFrameNs;
		lastFrameNs = nowNs;
		if (prev == 0L) {
			return bypassed;
		}
		long dtNs = nowNs - prev;
		if (dtNs <= 0L) {
			return bypassed;
		}
		long refreshPeriodNs = 1_000_000_000L / refreshHz;
		long fastThresholdNs = (refreshPeriodNs * 70L) / 100L;
		long syncedThresholdNs = (refreshPeriodNs * 82L) / 100L;
		if (dtNs < fastThresholdNs) {
			fastStreak++;
			blockingStreak = 0;
			if (!bypassed && fastStreak >= FAST_STREAK_TRIGGER) {
				bypassed = true;
				bypassedSinceNs = nowNs;
			}
		} else if (dtNs >= syncedThresholdNs) {
			fastStreak = 0;
		}
		return bypassed;
	}

	/**
	 * Records blocking time inside {@code GpuSurface.present()} while software fallback is active.
	 * If hardware VSync starts blocking on VBlank again (e.g. after returning from an overlay or
	 * toggling a driver setting), clears {@link #isBypassed()} so software waits do not fight VBlank.
	 */
	public void observePresentBlockWhileBypassed(long presentBlockNs, int refreshHz) {
		if (!bypassed || refreshHz <= 0 || presentBlockNs <= 0L) {
			return;
		}
		long refreshPeriodNs = 1_000_000_000L / refreshHz;
		long blockingThresholdNs = (refreshPeriodNs * 45L) / 100L;
		if (presentBlockNs >= blockingThresholdNs) {
			blockingStreak++;
			if (blockingStreak >= RESYNC_STREAK_TRIGGER) {
				bypassed = false;
				fastStreak = 0;
				blockingStreak = 0;
				lastFrameNs = 0L;
			}
		} else {
			blockingStreak = 0;
		}
	}

	public boolean isBypassed() {
		return bypassed;
	}
}
