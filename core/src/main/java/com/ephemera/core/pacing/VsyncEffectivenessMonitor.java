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
 *
 * <p>The reported refresh rate can belong to the wrong monitor (e.g. a 60 Hz primary while the
 * window presents on a 240 Hz secondary), which makes genuinely VBlank-synced frames look "fast".
 * A {@code present()} that blocks for {@link #VBLANK_BLOCK_EVIDENCE_NS} or longer is direct
 * evidence the presentation engine is waiting on VBlank (a bypassed, non-blocking present returns
 * in well under 0.3 ms), so it vetoes the fast-frame streak regardless of the reported refresh.
 */
public final class VsyncEffectivenessMonitor {
	/** Consecutive frames faster than 70% of display period (~1.43x refresh) required to trip. */
	static final int FAST_STREAK_TRIGGER = 24;
	private static final int ABOVE_CAP_TRIGGER = 8;
	/** Consecutive blocking presents (>= 45% of display period) required to resume trusting VSync. */
	static final int RESYNC_STREAK_TRIGGER = 8;
	/** A present() blocking at least this long is synchronizing to VBlank, whatever the reported refresh. */
	static final long VBLANK_BLOCK_EVIDENCE_NS = 1_500_000L;
	private boolean bypassed;
	private int fastStreak;
	private int aboveCapStreak;
	private int blockingStreak;
	private long lastFrameNs;
	private int lastRefreshHz;

	public void reset() {
		bypassed = false;
		fastStreak = 0;
		aboveCapStreak = 0;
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
		return observeVsyncFrame(nowNs, refreshHz, softwarePaced, 0);
	}

	/** A matching explicit cap lets us enforce the player's limit as soon as the
	 * initial swapchain burst is over, even if the reported monitor is wrong. */
	public boolean observeVsyncFrame(long nowNs, int refreshHz, boolean softwarePaced, int explicitFps) {
		if (refreshHz <= 0) {
			return bypassed;
		}
		if (refreshHz != lastRefreshHz) {
			reset();
			lastRefreshHz = refreshHz;
			lastFrameNs = nowNs;
			return false;
		}
		if (bypassed) {
			// Keep pacing while present timing passively checks whether VBlank has resumed.
			return true;
		}
		if (softwarePaced) {
			aboveCapStreak = 0;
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
		aboveCapStreak = explicitFps == refreshHz && dtNs < refreshPeriodNs / 2 ? aboveCapStreak + 1 : 0;
		long fastThresholdNs = (refreshPeriodNs * 70L) / 100L;
		long syncedThresholdNs = (refreshPeriodNs * 82L) / 100L;
		if (dtNs < fastThresholdNs) {
			fastStreak++;
			if (fastStreak >= FAST_STREAK_TRIGGER || aboveCapStreak >= ABOVE_CAP_TRIGGER) {
				bypassed = true;
			}
		} else if (dtNs >= syncedThresholdNs) {
			fastStreak = 0;
		}
		return bypassed;
	}

	/**
	 * Records blocking time inside {@code GpuSurface.present()} for every presented frame while
	 * plain FIFO VSync is requested. While trusting VSync, a VBlank-length block resets the
	 * fast-frame streak so a wrong-monitor refresh reading cannot engage a software refresh cap;
	 * while bypassed, it feeds {@link #observePresentBlockWhileBypassed(long, int)}.
	 */
	public void observePresentBlock(long presentBlockNs, int refreshHz) {
		if (presentBlockNs < 0L) {
			return;
		}
		if (bypassed) {
			observePresentBlockWhileBypassed(presentBlockNs, refreshHz);
		} else if (presentBlockNs >= VBLANK_BLOCK_EVIDENCE_NS) {
			fastStreak = 0;
			aboveCapStreak = 0;
		}
	}

	/**
	 * Records blocking time inside {@code GpuSurface.present()} while software fallback is active.
	 * If hardware VSync starts blocking on VBlank again (e.g. after returning from an overlay or
	 * toggling a driver setting), clears {@link #isBypassed()} so software waits do not fight VBlank.
	 */
	public void observePresentBlockWhileBypassed(long presentBlockNs, int refreshHz) {
		if (!bypassed || refreshHz <= 0 || presentBlockNs < 0L) {
			return;
		}
		long refreshPeriodNs = 1_000_000_000L / refreshHz;
		long blockingThresholdNs = (refreshPeriodNs * 45L) / 100L;
		if (presentBlockNs >= blockingThresholdNs) {
			blockingStreak++;
			if (blockingStreak >= RESYNC_STREAK_TRIGGER) {
				bypassed = false;
				fastStreak = 0;
				aboveCapStreak = 0;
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

	/** Latest Ready can block in acquire even with VSync off. */
	public static boolean presentationPacesInput(boolean vsync, boolean bypassed, boolean latestReady, boolean async) {
		return (vsync && !bypassed) || (latestReady && !async);
	}

	/**
	 * Whether a VSync frame with an explicit sub-refresh FPS cap (such as the standard G-Sync/VRR
	 * setup of VSync On + cap below refresh, or a 60 fps cap on a 144 Hz display) should use
	 * two-stage pre-present pacing instead of falling through to post-swap limiting.
	 *
	 * <p>Below display refresh, Ephemera already paces in software (the presentation queue does not
	 * fill and block on VBlank); using two-stage pre-present pacing aligns present cadence and
	 * eliminates the 20 Hz tick-frame sawtooth that post-swap limiting introduces.
	 */
	public static boolean prePresentPacesUnderVsync(boolean vsync, boolean fifoLatestReady, boolean bypassed,
													int targetFps, int refreshHz) {
		return vsync && !fifoLatestReady && !bypassed && targetFps > 0 && refreshHz > 0 && targetFps < refreshHz;
	}

	/**
	 * A foreground software cap gives both backends a stable deadline, including
	 * FIFO latest-ready with VSync enabled. Blocking VSync owns its own cadence.
	 * Above refresh multiple submissions may compete for one scanout.
	 */
	public static boolean shouldSmoothRecovery(boolean vsync, boolean activeFifoLatestReady, int targetFps,
											  int refreshHz, boolean windowActive, boolean windowMinimized) {
		return (!vsync || activeFifoLatestReady) && targetFps > 0 && targetFps <= refreshHz
			&& windowActive && !windowMinimized;
	}

	/**
	 * How many refreshes each capped frame should stay up, or 0 if the cap does not divide the
	 * refresh rate. A cap just below refresh is a deliberate choice on variable refresh displays.
	 */
	public static int refreshesPerFrame(int targetFps, int refreshHz) {
		if (targetFps <= 0 || refreshHz <= 0) return 0;
		int count = refreshHz / targetFps;
		return count >= 1 && count <= 4 && count * targetFps == refreshHz ? count : 0;
	}

	/**
	 * Whether this frame should yield its cadence to the presentation engine instead of software
	 * pacing. {@code FIFO_LATEST_READY} never blocks in {@code present()}, so fast frame heads are
	 * expected there rather than a sign of bypassed VSync: it defers unless an explicit cap is set
	 * ({@code targetFps > 0}, from the user or capture mode), which is then paced in software.
	 */
	public static boolean defersToVsync(boolean vsync, boolean fifoLatestReady, boolean bypassed, int targetFps) {
		if (!vsync) {
			return false;
		}
		return fifoLatestReady ? targetFps <= 0 : !bypassed;
	}

	/**
	 * Whether an uncapped frame should be capped to the display refresh rate in software. Only
	 * plain FIFO VSync that the driver/WSI bypassed qualifies; a software refresh cap under
	 * {@code FIFO_LATEST_READY} would drift against VBlank and never recover.
	 */
	public static boolean capsToRefresh(boolean vsync, boolean fifoLatestReady, boolean effectiveVsync, int targetFps) {
		return vsync && !fifoLatestReady && !effectiveVsync && targetFps <= 0;
	}

	/**
	 * Whether the VRR-safe VBlank delta quantizer should observe presents and quantize fixed-refresh
	 * wakeup wobble on this frame.
	 *
	 * <p>Covers genuine hardware VSync frames (when not bypassed or software-sub-refresh capped) AND
	 * uncapped {@code VK_PRESENT_MODE_FIFO_LATEST_READY_KHR} frames (e.g. AMD Windows Vulkan with
	 * VSync Off + synchronous tear-free fallback, where the swapchain still scans out on VBlank once queued images
	 * fill). Under VRR or true uncapped presentation, the quantizer auto-disengages via its
	 * fixed-refresh lock detector.
	 */
	public static boolean shouldQuantizeVsync(boolean effectiveVsync, boolean activeFifoLatestReady, boolean async,
											  boolean bypassed, boolean softwareSubRefresh,
											  int targetFps, boolean windowActive, boolean windowMinimized) {
		if (!windowActive || windowMinimized || softwareSubRefresh) {
			return false;
		}
		if (effectiveVsync) {
			return !bypassed;
		}
		return activeFifoLatestReady && !async && targetFps <= 0;
	}
}
