package com.ephemera.platform;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.diagnostics.InputTiming;
import com.ephemera.core.platform.MouseReportCadence;
import com.ephemera.core.platform.RawMouseResampler;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.visuals.VisualsDiagnostics;
import net.minecraft.client.Minecraft;
import org.lwjgl.sdl.SDL_Event;
import org.lwjgl.sdl.SDL_KeyboardEvent;
import org.lwjgl.sdl.SDL_MouseMotionEvent;

import static org.lwjgl.sdl.SDLEvents.*;
import static org.lwjgl.sdl.SDLKeycode.SDLK_ESCAPE;
import static org.lwjgl.sdl.SDLTimer.SDL_GetTicksNS;

/** Client thread only. Copy scalars while the SDL event is valid, never retain native memory. */
public final class SdlMouseInput {
	private static final MouseReportCadence CADENCE = new MouseReportCadence();
	private static RawMouseResampler sampler;
	private static long eventNs, latestNs;
	private static int eventDevice, device;
	private static boolean observing, latestWasLate;
	static boolean late;

	private SdlMouseInput() {}

	public static void begin(SDL_Event event) {
		if (sampler == null && !observing) return;
		long motion = event.address() + SDL_Event.MOTION;
		eventNs = SDL_MouseMotionEvent.ntimestamp(motion);
		eventDevice = SDL_MouseMotionEvent.nwhich(motion);
	}

	public static void end() {
		eventNs = 0;
	}

	public static void accept(double dx, double dy) {
		if (sampler == null && !observing) return;
		if (eventNs == 0 || eventDevice < 0 || !Double.isFinite(dx) || !Double.isFinite(dy)) {
			resetCadence();
			return;
		}
		if (dx == 0 && dy == 0) return;
		if (device != eventDevice) resetCadence();
		device = eventDevice;
		latestNs = eventNs;
		latestWasLate = late;
		if (sampler != null) sampler.addRelative(dx, dy, eventNs, CADENCE.observe(eventNs));
	}

	public static void inputBoundary(SDL_Event event) {
		if (sampler != null && !canPass(event.address())) interruptTurn();
	}

	/** Leave repeats and controller-axis noise in SDL for normal dispatch. Never run key handlers during rendering. */
	static boolean canPass(long address) {
		return switch (SDL_Event.ntype(address)) {
			case SDL_EVENT_GAMEPAD_AXIS_MOTION, SDL_EVENT_JOYSTICK_AXIS_MOTION -> true;
			case SDL_EVENT_KEY_DOWN -> SDL_KeyboardEvent.nrepeat(address + SDL_Event.KEY)
				&& SDL_KeyboardEvent.nkey(address + SDL_Event.KEY) != SDLK_ESCAPE;
			default -> false;
		};
	}

	/** A click ends the turn, but the mouse still reports at the same rate. */
	public static void interruptTurn() {
		if (sampler != null) sampler.interruptTurn();
	}

	public static void resetCadence() {
		CADENCE.reset();
		interruptTurn();
	}

	public static void reset() {
		if (sampler != null) CADENCE.reset();
		observing = false;
		sampler = null;
		eventNs = latestNs = 0;
	}

	public static RawMouseResampler sample(Minecraft mc) {
		var probe = VisualsDiagnostics.inputProbe();
		boolean smooth = EphemeraCommon.config().windowsMouseResampling && Win32BufferedRawMouse.isSupported();
		if ((!smooth && probe == null && sampler == null) || mc.level == null || !mc.isWindowActive()
				|| !mc.mouseHandler.isMouseGrabbed() || mc.player == null) {
			reset();
			return null;
		}
		if (mc.isPaused() || mc.gui.screen() != null || mc.gui.overlay() != null) {
			// Vanilla can still turn the player while an overlay is up and the cursor is grabbed.
			var remainder = releaseRemainder();
			reset();
			return remainder;
		}
		return sample(smooth, probe, smooth || latestNs != 0 ? SDL_GetTicksNS() : 0,
			smooth ? EphemeraPacerRuntime.mouseFrameDeadlineNs() : 0);
	}

	static RawMouseResampler sample(boolean smooth, InputTiming probe, long now, long deadline) {
		observing = probe != null;
		if (latestNs != 0 && probe != null) probe.motion(latestNs, now, latestWasLate);
		if (latestNs > now) resetCadence();
		latestNs = 0;
		if (!smooth) return releaseRemainder();
		if (sampler == null) sampler = new RawMouseResampler();
		// Deadlines are used only for their spacing. Event ages stay on the SDL clock.
		sampler.sample(now, deadline);
		return sampler;
	}

	/** Effective SDL mouse resampling status for diagnostics logging (independent of Win32 buffered worker). */
	public static String resamplingStateLabel() {
		if (!EphemeraCommon.config().windowsMouseResampling) {
			return "off";
		}
		return Win32BufferedRawMouse.isSupported() ? "active(sdl)" : "inactive(unsupported)";
	}

	static RawMouseResampler releaseRemainder() {
		var previous = sampler;
		if (previous != null) {
			resetCadence();
			// interruptTurn discarded all interpolation slots. Only the carry remains.
			previous.sample(0);
			sampler = null;
		}
		return previous;
	}
}
