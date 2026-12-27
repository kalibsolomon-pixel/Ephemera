package com.ephemera.platform;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.platform.PollingRateMonitor;
import com.ephemera.ui.EphemeraSettingsScreen;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Client-side owner of {@link PollingRateMonitor}: tracks mouse report frequency during active
 * Windows gameplay, logs explicit input-mode transitions, and delivers a one-time non-intrusive
 * {@link SystemToast} only on non-combat menu screens if sustained high polling rates
 * (&ge; 2,500 Hz) repeatedly coincide with &ge; 3 ms input-poll stalls.
 */
public final class PollingRateService {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/Input");
	private static final SystemToast.SystemToastId WARNING_TOAST = new SystemToast.SystemToastId(9000L);
	private static final PollingRateMonitor MONITOR = new PollingRateMonitor();

	private static String lastLoggedMode = "";
	private static String lastLoggedResampling = "";
	private static String activeMode = "uninitialized";
	private static String pendingMode = "";

	private PollingRateService() {}

	/** Worker-thread safe: increments lock-free packet counter from Win32BufferedRawMouse. */
	public static void recordBufferedPackets(int packetCount) {
		if (Win32DisplayRuntime.IS_WINDOWS) {
			MONITOR.recordBufferedPackets(packetCount);
		}
	}

	/** Render thread: counts an accepted nonzero vanilla raw mouse move during grabbed gameplay. */
	public static void recordVanillaRawMove() {
		if (Win32DisplayRuntime.IS_WINDOWS) {
			MONITOR.recordVanillaRawMove(System.nanoTime());
		}
	}

	/** Render thread: called on world join/unload, server transfer, or settings change. */
	public static void onLifecycleTransition() {
		pendingMode = "";
		if (Win32DisplayRuntime.IS_WINDOWS) {
			MONITOR.onLifecycleTransition(System.nanoTime());
		}
	}

	/**
	 * Render thread: updates active input context once per frame, logs gameplay input-mode
	 * transitions cleanly, and delivers any pending warning toast only on non-combat menu screens.
	 */
	public static void onFrameContext(Minecraft mc, boolean bufferedActive, boolean boundedPollActive, long nowNs) {
		if (!Win32DisplayRuntime.IS_WINDOWS) {
			return;
		}
		if (mc == null) {
			MONITOR.onFrameContext(false, false, false, false, nowNs);
			return;
		}
		Screen screen = mc.gui != null ? mc.gui.screen() : null;
		boolean overlayOpen = mc.gui != null && mc.gui.overlay() != null;
		boolean screenOpen = screen != null || overlayOpen;
		boolean grabbed = mc.mouseHandler != null && mc.mouseHandler.isMouseGrabbed();
		boolean foregroundGameplay = mc.level != null
			&& mc.isWindowActive()
			&& !mc.isPaused()
			&& !screenOpen
			&& !RenderPlatform.isWindowMinimized(mc);
		boolean vanillaRaw = RenderPlatform.isRawMouseInputEnabled(mc);

		MONITOR.onFrameContext(foregroundGameplay, grabbed, bufferedActive, vanillaRaw, nowNs);

		if (foregroundGameplay && grabbed) {
			String mode = describeMode(bufferedActive, boundedPollActive, vanillaRaw);
			String resamplingState = RenderPlatform.mouseResamplingState(bufferedActive);
			activeMode = mode;
			// A single vanilla poll on a grab/screen handoff is required. Avoid two
			// synchronous launcher log writes for the trip out of ordered polling and back.
			if ((lastLoggedMode.isEmpty() || mode.equals(pendingMode) || !resamplingState.equals(lastLoggedResampling))
					&& (!mode.equals(lastLoggedMode) || !resamplingState.equals(lastLoggedResampling))) {
				lastLoggedMode = mode;
				lastLoggedResampling = resamplingState;
				var cfg = EphemeraCommon.config();
				LOGGER.info("Active mouse input mode: {} (bufferedConfig={}, rawInput={}, resampling={})",
					mode, cfg.windowsBufferedRawMouseInput, vanillaRaw, resamplingState);
			}
			pendingMode = mode;
		} else {
			pendingMode = "";
		}

		// Deliver the one-time warning toast ONLY on non-combat menu screens (never mid-fight,
		// and never on transient gameplay screens like inventory or chat).
		boolean safeToShowToast = !overlayOpen && (
			mc.level == null
				|| mc.isPaused()
				|| screen instanceof PauseScreen
				|| screen instanceof EphemeraSettingsScreen
				|| screen instanceof OptionsSubScreen
		);
		if (safeToShowToast && MONITOR.isWarningPending()) {
			boolean enabled = EphemeraCommon.config().highPollingRateWarning;
			int hz = MONITOR.consumePendingWarningIfSafe(true, enabled);
			if (hz > 0) {
				String formattedHz = String.format(Locale.ROOT, "%,d", hz);
				LOGGER.info("High mouse polling rate warning triggered (~{} Hz during repeated >=3 ms input-poll stalls; mode={})",
					formattedHz, activeMode);
				Component title = Component.translatableWithFallback(
					"ephemera.toast.highPollingRate.title",
					"High mouse polling rate"
				);
				Component body = Component.translatableWithFallback(
					"ephemera.toast.highPollingRate.body",
					"Detected ~%s Hz mouse input during input stalls. If aiming feels jittery, try 1,000–2,000 Hz.",
					formattedHz
				);
				RenderPlatform.showSystemToast(mc, WARNING_TOAST, title, body);
			}
		}
	}

	/** Render thread: called immediately after an actual executed OS input poll. */
	public static void onPollCompleted(long pollDurationNs, long nowNs) {
		if (Win32DisplayRuntime.IS_WINDOWS) {
			MONITOR.onPollCompleted(pollDurationNs, nowNs, EphemeraCommon.config().highPollingRateWarning);
		}
	}

	/** Rounded last trustworthy mouse report rate in Hz for Settings UI, or 0 if not measured yet. */
	public static int displayedHz() {
		return Win32DisplayRuntime.IS_WINDOWS ? MONITOR.displayedHz() : 0;
	}

	/** Unrounded observed mouse report rate in Hz for diagnostics. */
	public static int rawObservedHz() {
		return Win32DisplayRuntime.IS_WINDOWS ? MONITOR.rawObservedHz() : 0;
	}

	/** Human-readable current active input mode label for diagnostics. */
	public static String activeModeLabel() {
		return activeMode;
	}

	public static String describeMode(boolean bufferedActive, boolean boundedPollActive, boolean vanillaRaw) {
		if (bufferedActive) {
			return boundedPollActive ? "buffered+bounded" : "buffered+vanilla";
		}
		return vanillaRaw ? "unbuffered+vanilla(raw)" : "unbuffered+vanilla(legacy)";
	}
}
