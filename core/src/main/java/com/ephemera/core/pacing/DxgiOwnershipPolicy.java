package com.ephemera.core.pacing;

import com.ephemera.core.render.GlVendor;
import java.util.regex.Pattern;

/**
 * Pure state machine deciding when Windows async DXGI Flip-Model presentation may take or retain
 * ownership of the game window.
 *
 * <p>Entering DXGI requires an active uncapped throughput frame. Once DXGI already owns the
 * window, keeping it through transient non-gameplay or menu-capped frames (server transfers,
 * loading/disconnect screens, pause, or unfocused-not-minimized windows) eliminates expensive
 * DXGI-to-WSI handoffs and DWM Independent Flip transitions while still releasing ownership
 * immediately whenever native presentation is required (VSync, an explicit user gameplay FPS cap,
 * exclusive fullscreen, minimize, capture, or a backend-specific blocker).
 */
public final class DxgiOwnershipPolicy {
	private DxgiOwnershipPolicy() {}

	/** Unset and explicit auto share adapter selection, failure handling and crash protection. */
	public static boolean vulkanAutomatic(String property) {
		return property == null || "auto".equalsIgnoreCase(property);
	}

	/** Probe and presentation must agree on the selected adapter. */
	public static boolean vulkanAllowed(String property, int vendor, boolean discrete, String renderer) {
		if ("force".equalsIgnoreCase(property)) return true;
		if (vendor != 0x1002) return false;
		return "true".equalsIgnoreCase(property) || (vulkanAutomatic(property)
			&& discrete && renderer != null && MODERN_RX.matcher(renderer).find());
	}

	private static final Pattern MODERN_RX = Pattern.compile(
		"\\bRadeon\\s*(?:\\(TM\\))?\\s*RX\\s*[679]\\d{3}(?:M|S)?(?:\\s*(?:XTX|XT|GRE|XL))?\\b",
		Pattern.CASE_INSENSITIVE);

	/** Only the unset GL property selects hardware defaults. GL auto uses a stall trial. */
	public static boolean glDefault(String property, String vendor, String renderer) {
		return property == null && renderer != null && GlVendor.isAmdOrAtiVendor(vendor)
			&& MODERN_RX.matcher(renderer).find() && !GlVendor.isIntegrated(renderer, vendor);
	}

	/** Per-surface sampler for explicit GL auto trials. Restart after a gap or configuration change. */
	public static final class GlTrial {
		private long start, last, firstStall;
		private int stalls, fastFrames;

		public boolean observe(long now, long swapNs) {
			if (last == 0L || now - last >= 100_000_000L) {
				reset();
				start = now;
			}
			// Count isolated swap hitches only. A steady GPU-bound cadence or a single
			// contiguous slowdown must never count as several independent stalls.
			boolean fastBaseline = fastFrames >= 32;
			fastFrames = last != 0L && now - last < 2_000_000L && swapNs < 2_000_000L
				? Math.min(32, fastFrames + 1) : 0;
			last = now;
			if (!fastBaseline || now - start < 2_000_000_000L || swapNs < 8_000_000L) return false;
			if (stalls == 0 || now - firstStall > 5_000_000_000L) {
				firstStall = now;
				stalls = 0;
			}
			return ++stalls >= 3;
		}

		public void reset() {
			start = last = firstStall = 0L;
			stalls = fastFrames = 0;
		}
	}

	/** Delay a downward D3D latency change while older copies are still outstanding.
	 * A negative fence is a device failure and must be handled by the caller. */
	public static boolean deferGlLatencyReduction(int applied, int target, long presented, long completed, int deferred) {
		return target > 0 && target < applied && completed >= 0 && presented - completed > target && deferred < 32;
	}

	/** Explicit requests only. Never infer a Vulkan request from OpenGL hardware eligibility. */
	public static boolean isRequested(String property) {
		return "true".equalsIgnoreCase(property) || "force".equalsIgnoreCase(property);
	}

	/**
	 * Returns {@code true} if DXGI should present the current frame.
	 *
	 * @param dxgiAlreadyActive        whether the DXGI presenter currently owns the window
	 * @param nativeRequired           hard native-only blocker (VSync, exclusive fullscreen, minimized,
	 *                                 capture, backend disabled/failed, Vulkan ULTRA/Reflex/OOD, etc.)
	 * @param uncappedThroughputFrame  normal foreground uncapped gameplay throughput frame
	 * @param userGameplayCapActive    true when the user configured a gameplay FPS cap (ignoring
	 *                                 vanilla's 60 FPS out-of-level cap and unfocused limiter)
	 * @param transientMenuOrUnfocused true for transient states where staying on DXGI avoids
	 *                                 handoff stalls (no level / loading / disconnect / pause / unfocused,
	 *                                 including frames that began transient before a mid-frame focus return
	 *                                 or unpause while {@code uncappedThroughputFrame} is still {@code false})
	 */
	public static boolean shouldUseDxgi(
		boolean dxgiAlreadyActive,
		boolean nativeRequired,
		boolean uncappedThroughputFrame,
		boolean userGameplayCapActive,
		boolean transientMenuOrUnfocused
	) {
		if (nativeRequired || userGameplayCapActive) {
			return false;
		}
		if (uncappedThroughputFrame) {
			return true;
		}
		return dxgiAlreadyActive && transientMenuOrUnfocused;
	}

	/**
	 * Returns {@code true} when a frame presented through sticky DXGI needs a brief bounded
	 * prompt-display drain so loading, disconnect, pause, or low-FPS unfocused screens appear
	 * immediately without waiting for another render tick to poll completion.
	 */
	public static boolean needsPromptDisplayDrain(
		boolean uncappedThroughputFrame,
		boolean transientMenuOrUnfocused
	) {
		return !uncappedThroughputFrame && transientMenuOrUnfocused;
	}
}
