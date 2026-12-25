package com.ephemera.mixin.client.engine;

import com.ephemera.EphemeraCommon;
import com.ephemera.platform.PollingRateService;
import com.ephemera.platform.Win32BoundedPump;
import com.ephemera.platform.Win32BufferedRawMouse;
import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.ephemera.visuals.VisualsDiagnostics;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Integrates {@link Win32BufferedRawMouse} into {@link MouseHandler} on MC 26.2 (GLFW):
 * activates off-thread {@code GetRawInputBuffer} polling when the cursor is grabbed with Raw Mouse
 * Input enabled, drains accumulated relative deltas directly into {@code accumulatedDX/DY}, and
 * restores vanilla GLFW handling cleanly on ungrab, focus loss, or absolute-pointer fallback.
 * Stands down automatically when Ixeris is installed.
 */
@Mixin(MouseHandler.class)
abstract class MouseBufferedRawInputMixin {
	@Shadow @Final private Minecraft minecraft;
	@Shadow private boolean mouseGrabbed;
	@Shadow private boolean ignoreFirstMove;
	@Shadow private double xpos;
	@Shadow private double ypos;
	@Shadow private double accumulatedDX;
	@Shadow private double accumulatedDY;

	@Inject(method = "grabMouse", at = @At("RETURN"))
	private void ephemera$onGrabMouse(CallbackInfo ci) {
		if (this.mouseGrabbed
			&& this.minecraft.isWindowActive()
			&& this.minecraft.options.rawMouseInput().get()
			&& EphemeraCommon.config().windowsBufferedRawMouseInput) {
			Win32BufferedRawMouse.activate();
		}
	}

	@Inject(method = "releaseMouse", at = @At("HEAD"))
	private void ephemera$onReleaseMouse(CallbackInfo ci) {
		if (Win32BufferedRawMouse.isRequested()) {
			this.ignoreFirstMove = true;
		}
		// Never block the render thread up to 5 ms on every GUI open: releaseMouse transitions
		// to GLFW_CURSOR_NORMAL rather than handing WM_INPUT back to GLFW.
		Win32BufferedRawMouse.deactivateAsync();
	}

	@Inject(method = "onMove", at = @At("HEAD"), cancellable = true)
	private void ephemera$reassertIfGlfwReclaimed(long window, double x, double y, CallbackInfo ci) {
		if (Win32BufferedRawMouse.isActive()
			&& this.mouseGrabbed
			&& this.minecraft.isWindowActive()
			&& this.minecraft.options.rawMouseInput().get()) {
			// GLFW only delivers cursor callbacks while rawMouseMotion is on if WM_SETFOCUS or
			// updateRawMouseInput re-registered GLFW's HWND; reclaim WM_INPUT off-thread. Preserve
			// normal relative motion so focus/reclaim never drops aim, while ignoring huge snap jumps.
			double dx = x - this.xpos;
			double dy = y - this.ypos;
			this.xpos = x;
			this.ypos = y;
			if (!this.ignoreFirstMove && Math.abs(dx) < 512.0 && Math.abs(dy) < 512.0 && (dx != 0.0 || dy != 0.0)) {
				this.accumulatedDX += dx;
				this.accumulatedDY += dy;
				this.minecraft.getFramerateLimitTracker().onInputReceived();
			} else if (this.ignoreFirstMove) {
				this.ignoreFirstMove = false;
			}
			Win32DisplayRuntime.forceNextPollEvents();
			Win32BoundedPump.forceVanillaNextPoll();
			Win32BufferedRawMouse.reassertRegistrationAsync();
			ci.cancel();
		} else if (this.mouseGrabbed
			&& this.minecraft.isWindowActive()
			&& this.minecraft.options.rawMouseInput().get()
			&& !this.ignoreFirstMove
			&& this.minecraft.getWindow() != null
			&& window == this.minecraft.getWindow().handle()
			&& (x != this.xpos || y != this.ypos)) {
			PollingRateService.recordVanillaRawMove();
		}
	}

	@Inject(method = "handleAccumulatedMovement", at = @At("HEAD"))
	private void ephemera$drainBufferedRawMouse(CallbackInfo ci) {
		Win32BufferedRawMouse.onFrame();
		boolean rawOpt = this.minecraft.options.rawMouseInput().get();
		boolean windowActive = this.minecraft.isWindowActive();
		if (!Win32BufferedRawMouse.isSupported()) {
			if (Win32BufferedRawMouse.tryCompletePendingGlfwRestore(
					this.minecraft.getWindow()::updateRawMouseInput, rawOpt, this.mouseGrabbed, windowActive)) {
				this.ignoreFirstMove = true;
			}
			ephemera$recordDiagMouseSample(windowActive);
			return;
		}
		boolean shouldBeActive = this.mouseGrabbed
			&& windowActive
			&& rawOpt
			&& EphemeraCommon.config().windowsBufferedRawMouseInput;
		// isRequested() covers a registration still pending on the input thread, so neither branch
		// re-posts every frame while it is in flight.
		if (shouldBeActive && !Win32BufferedRawMouse.isRequested()) {
			Win32BufferedRawMouse.activate();
		} else if (!shouldBeActive && Win32BufferedRawMouse.isRequested()) {
			this.ignoreFirstMove = true;
			Win32BufferedRawMouse.deactivateAndRestoreGlfw(
				this.minecraft.getWindow()::updateRawMouseInput, rawOpt, this.mouseGrabbed, windowActive);
			ephemera$recordDiagMouseSample(windowActive);
			return;
		} else if (!shouldBeActive) {
			if (Win32BufferedRawMouse.tryCompletePendingGlfwRestore(
					this.minecraft.getWindow()::updateRawMouseInput, rawOpt, this.mouseGrabbed, windowActive)) {
				this.ignoreFirstMove = true;
			}
			ephemera$recordDiagMouseSample(windowActive);
			return;
		}
		if (!Win32BufferedRawMouse.isActive()) {
			ephemera$recordDiagMouseSample(windowActive);
			return;
		}
		var sampled = Win32BufferedRawMouse.sampleMotion(VisualsDiagnostics.inputProbe());
		if (sampled.dx() != 0 || sampled.dy() != 0) {
			// Apply relative device counts directly without touching xpos/ypos or ignoreFirstMove:
			// GLFW's virtual cursor stays frozen at the grab origin while Win32BufferedRawMouse
			// owns WM_INPUT, so drifting xpos/ypos causes phantom snaps (or dropped turns) whenever
			// GLFW fires onMove, and clearing ignoreFirstMove early lets GLFW's queued post-warp
			// callback jump the camera.
			this.accumulatedDX += sampled.dx();
			this.accumulatedDY += sampled.dy();
			// Vanilla handleAccumulatedMovement immediately reports nonzero motion to the limiter.
		}
		ephemera$recordDiagMouseSample(windowActive);
	}

	private void ephemera$recordDiagMouseSample(boolean windowActive) {
		if (!FrameStallDiagnostics.isInputDiagEnabled()) {
			return;
		}
		boolean foregroundGameplay = this.mouseGrabbed
			&& windowActive
			&& this.minecraft.level != null
			&& !this.minecraft.isPaused()
			&& (this.minecraft.gui == null || (this.minecraft.gui.screen() == null && this.minecraft.gui.overlay() == null));
		if (foregroundGameplay) {
			FrameStallDiagnostics.recordGameplayMouseSample(
				this.accumulatedDX != 0.0 || this.accumulatedDY != 0.0,
				System.nanoTime()
			);
		}
	}
}
