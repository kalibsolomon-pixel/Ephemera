package com.ephemera.mixin.client.engine;

import com.ephemera.EphemeraCommon;
import com.ephemera.platform.Win32BufferedRawMouse;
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
		Win32BufferedRawMouse.deactivate();
	}

	@Inject(method = "onMove", at = @At("HEAD"))
	private void ephemera$reassertIfGlfwReclaimed(long window, double x, double y, CallbackInfo ci) {
		if (Win32BufferedRawMouse.isActive()
			&& this.mouseGrabbed
			&& this.minecraft.isWindowActive()
			&& this.minecraft.options.rawMouseInput().get()) {
			// GLFW only delivers cursor callbacks while rawMouseMotion is on if WM_SETFOCUS or
			// updateRawMouseInput re-registered GLFW's HWND; reclaim WM_INPUT off-thread.
			Win32BufferedRawMouse.reassertRegistrationAsync();
		}
	}

	@Inject(method = "handleAccumulatedMovement", at = @At("HEAD"))
	private void ephemera$drainBufferedRawMouse(CallbackInfo ci) {
		if (!Win32BufferedRawMouse.isSupported()) {
			if (Win32BufferedRawMouse.consumeNeedsGlfwRestore()) {
				this.minecraft.getWindow().updateRawMouseInput(this.minecraft.options.rawMouseInput().get());
			}
			return;
		}
		boolean rawOpt = this.minecraft.options.rawMouseInput().get();
		boolean shouldBeActive = this.mouseGrabbed
			&& this.minecraft.isWindowActive()
			&& rawOpt
			&& EphemeraCommon.config().windowsBufferedRawMouseInput;
		if (shouldBeActive && !Win32BufferedRawMouse.isActive()) {
			Win32BufferedRawMouse.activate();
		} else if (!shouldBeActive && Win32BufferedRawMouse.isActive()) {
			Win32BufferedRawMouse.deactivate();
			this.minecraft.getWindow().updateRawMouseInput(rawOpt);
			return;
		}
		if (!Win32BufferedRawMouse.isActive()) {
			return;
		}
		long dx = Win32BufferedRawMouse.takePendingDx();
		long dy = Win32BufferedRawMouse.takePendingDy();
		if (dx != 0L || dy != 0L) {
			if (this.ignoreFirstMove) {
				this.ignoreFirstMove = false;
			} else {
				this.accumulatedDX += (double) dx;
				this.accumulatedDY += (double) dy;
				this.xpos += (double) dx;
				this.ypos += (double) dy;
			}
		}
	}
}
