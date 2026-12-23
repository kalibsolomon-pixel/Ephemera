package com.ephemera.mixin.client.ui;

import com.ephemera.EphemeraCommon;
import com.ephemera.platform.BorderlessFlipWindow;
import com.ephemera.platform.FullscreenOption;
import com.ephemera.platform.FullscreenWindow;
import com.ephemera.platform.Win32DisplayRuntime;
import com.mojang.blaze3d.platform.Monitor;
import com.mojang.blaze3d.platform.ScreenManager;
import com.mojang.blaze3d.platform.VideoMode;
import com.mojang.blaze3d.platform.Window;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.glfw.GLFWNativeWin32;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Borderless fullscreen that switches live. With Borderless Flip Optimization on, the window matches
 * the monitor exactly, so Windows can show it without an extra copy.
 */
@Mixin(Window.class)
public abstract class WindowBorderlessMixin implements FullscreenWindow, BorderlessFlipWindow {
	@Shadow @Final private long handle;
	@Shadow @Final private ScreenManager screenManager;
	@Shadow private boolean fullscreen;
	@Shadow private int x;
	@Shadow private int y;
	@Shadow private int width;
	@Shadow private int height;
	@Shadow private int windowedX;
	@Shadow private int windowedY;
	@Shadow private int windowedWidth;
	@Shadow private int windowedHeight;

	@Shadow private void setMode() { throw new AssertionError(); }
	@Shadow private void refreshFramebufferSize() { throw new AssertionError(); }

	@Unique
	private boolean ephemera$borderless;
	@Unique
	private boolean ephemera$flip;

	@Unique
	private boolean ephemera$isLegacyWindowsBorderless() {
		return Win32DisplayRuntime.IS_WINDOWS && fullscreen && ephemera$borderless && !ephemera$flip;
	}

	@Inject(method = "setMode", at = @At("HEAD"), cancellable = true)
	private void ephemera$borderlessMode(CallbackInfo ci) {
		if (fullscreen && FullscreenOption.wantsBorderless()) {
			Monitor monitor = screenManager.findBestMonitor((Window) (Object) this);
			if (monitor == null) {
				return;
			}
			if (!ephemera$borderless && GLFW.glfwGetWindowMonitor(handle) == 0L) {
				windowedX = x;
				windowedY = y;
				windowedWidth = width;
				windowedHeight = height;
			}
			if (GLFW.glfwGetWindowAttrib(handle, GLFW.GLFW_MAXIMIZED) == GLFW.GLFW_TRUE) {
				GLFW.glfwRestoreWindow(handle);
			}
			VideoMode mode = monitor.getCurrentMode();
			ephemera$borderless = true;
			ephemera$flip = EphemeraCommon.config().borderlessFlipOptimization;
			int extra = ephemera$isLegacyWindowsBorderless() ? 1 : 0;
			int targetX = monitor.getX();
			int targetY = monitor.getY();
			int targetW = mode.getWidth();
			int targetH = mode.getHeight() + extra;

			GLFW.glfwSetWindowAttrib(handle, GLFW.GLFW_DECORATED, GLFW.GLFW_FALSE);
			GLFW.glfwSetWindowAttrib(handle, GLFW.GLFW_AUTO_ICONIFY, GLFW.GLFW_FALSE);
			GLFW.glfwSetWindowMonitor(handle, 0L, targetX, targetY, targetW, targetH, GLFW.GLFW_DONT_CARE);
			x = targetX;
			y = targetY;
			width = targetW;
			height = targetH;
			Win32DisplayRuntime.onBorderlessChanged(ephemera$hwnd(), true, ephemera$flip, targetX, targetY, targetW, targetH);
			refreshFramebufferSize();
			ci.cancel();
		} else if (ephemera$borderless) {
			ephemera$borderless = false;
			ephemera$flip = false;
			Win32DisplayRuntime.onBorderlessChanged(ephemera$hwnd(), false, false);
			GLFW.glfwSetWindowAttrib(handle, GLFW.GLFW_DECORATED, GLFW.GLFW_TRUE);
			GLFW.glfwSetWindowAttrib(handle, GLFW.GLFW_AUTO_ICONIFY, GLFW.GLFW_TRUE);
			// Vanilla saves the current bounds as the windowed ones when entering exclusive mode.
			x = windowedX;
			y = windowedY;
			width = windowedWidth;
			height = windowedHeight;
		}
	}

	@Override
	public void ephemera$reapplyFullscreen() {
		if (fullscreen) {
			setMode();
		}
	}

	@Override
	public void ephemera$reapplyBorderlessFlip() {
		if (ephemera$borderless) {
			setMode();
		}
	}

	@Override
	public boolean ephemera$isBorderlessFullscreen() {
		return ephemera$borderless;
	}

	@Override
	public boolean ephemera$isExclusiveFullscreen() {
		return fullscreen && !ephemera$borderless;
	}

	@Unique
	private long ephemera$hwnd() {
		return Win32DisplayRuntime.IS_WINDOWS ? GLFWNativeWin32.glfwGetWin32Window(handle) : 0L;
	}
}
