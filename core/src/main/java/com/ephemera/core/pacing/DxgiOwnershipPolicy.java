package com.ephemera.core.pacing;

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
