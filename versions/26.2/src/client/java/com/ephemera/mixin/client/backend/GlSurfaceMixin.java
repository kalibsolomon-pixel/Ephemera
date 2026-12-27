package com.ephemera.mixin.client.backend;

import com.ephemera.core.pacing.DxgiOwnershipPolicy;
import com.ephemera.platform.BorderlessFlipWindow;
import com.ephemera.platform.Win32BufferedRawMouse;
import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.backend.GlDxgiAsyncPresenter;
import com.ephemera.render.backend.GlEncoderBridge;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlSurface;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.systems.CommandEncoderBackend;
import com.mojang.blaze3d.systems.GpuSurface;
import com.mojang.blaze3d.textures.GpuTextureView;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Integrates {@link GlDxgiAsyncPresenter} on uncapped Windows OpenGL frames (with instant live
 * fallback to stock WGL {@code glfwSwapBuffers} for VSync, capped FPS, pause/title screens,
 * capture, or unsupported drivers) and notifies {@link EphemeraPacerRuntime} on surface
 * reconfiguration.
 */
@Mixin(GlSurface.class)
abstract class GlSurfaceMixin {
	@Shadow @Final private long windowHandle;
	@Shadow private int swapchainWidth;
	@Shadow private int swapchainHeight;

	@Unique private boolean ephemera$uncappedMode;
	@Unique private boolean ephemera$dxgiPresentedThisFrame;
	@Unique private DxgiOwnershipPolicy.GlTrial ephemera$trial;
	@Unique private boolean ephemera$sampleNative;
	@Unique private long ephemera$swapStart;

	@Inject(method = "configure", at = @At("RETURN"))
	private void ephemera$noteConfigure(GpuSurface.Configuration config, CallbackInfo ci) {
		EphemeraPacerRuntime.onSurfaceConfigured();
		if (!GlDxgiAsyncPresenter.ownsCurrentFrame()) GlDxgiAsyncPresenter.resetAutoTrial();
		if (ephemera$trial != null) ephemera$trial.reset();
		ephemera$sampleNative = false;
		boolean uncapped = config != null && config.presentMode() != GpuSurface.PresentMode.FIFO;
		this.ephemera$uncappedMode = uncapped;
		if (!uncapped) {
			GlDxgiAsyncPresenter.hideAndDrain();
		}
	}

	@Inject(method = "blitFromTexture", at = @At("HEAD"), cancellable = true)
	private void ephemera$asyncDxgiBlit(CommandEncoderBackend encoder, GpuTextureView textureView, CallbackInfo ci) {
		this.ephemera$dxgiPresentedThisFrame = false;
		ephemera$sampleNative = false;
		if (GlDxgiAsyncPresenter.isAutoTrial() && !GlDxgiAsyncPresenter.ownsCurrentFrame()) {
			// A native frame wait helper is created only for AMD on Windows.
			boolean eligible = ephemera$uncappedMode && encoder instanceof GlEncoderBridge bridge
				&& bridge.ephemera$nativeFrameWait() != null && Win32DisplayRuntime.isBorderlessActive()
				&& Win32BufferedRawMouse.isActive() && EphemeraPacerRuntime.allowGlFrameProbe()
				&& !EphemeraPacerRuntime.isTransientDxgiState(Minecraft.getInstance());
			if (!eligible) {
				GlDxgiAsyncPresenter.resetAutoTrial();
				if (ephemera$trial != null) ephemera$trial.reset();
				if (GlDxgiAsyncPresenter.needsDrainForNative()) GlDxgiAsyncPresenter.hideAndDrain();
				else GlDxgiAsyncPresenter.noteNativeFrame();
				return;
			}
			if (!GlDxgiAsyncPresenter.isEnabled()) {
				if (ephemera$trial == null) ephemera$trial = new DxgiOwnershipPolicy.GlTrial();
				ephemera$sampleNative = true;
				return;
			}
		}
		if (!GlDxgiAsyncPresenter.isEnabled()) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		boolean owns = GlDxgiAsyncPresenter.ownsCurrentFrame();
		boolean uncappedGameplay = this.ephemera$uncappedMode && EphemeraPacerRuntime.allowGlDeepQueue()
			&& (owns || !EphemeraPacerRuntime.isTransientDxgiState(mc));
		boolean stickyTransient = !uncappedGameplay && this.ephemera$uncappedMode && owns
			&& EphemeraPacerRuntime.canStayOnDxgiForTransientFrame(mc);
		boolean allow = uncappedGameplay || stickyTransient;
		if (!allow || textureView == null || !(textureView.texture() instanceof GlTexture glTex)) {
			// Real handoff to native WGL: hide and drain DXGI BEFORE native blit/swap so WGL never presents under a visible child HWND.
			if (GlDxgiAsyncPresenter.needsDrainForNative()) {
				GlDxgiAsyncPresenter.hideAndDrain();
			} else {
				GlDxgiAsyncPresenter.noteNativeFrame();
			}
			return;
		}
		boolean exclusiveFs = ephemera$isExclusiveFullscreen();
		if (exclusiveFs) {
			if (GlDxgiAsyncPresenter.needsDrainForNative()) {
				GlDxgiAsyncPresenter.hideAndDrain();
			} else {
				GlDxgiAsyncPresenter.noteNativeFrame();
			}
			return;
		}
		GlEncoderBridge glBridge = null;
		long priorSubmitIdx = 0L;
		if (encoder instanceof GlEncoderBridge bridge) {
			glBridge = bridge;
			bridge.ephemera$flushBeforeExternalPresent();
			priorSubmitIdx = bridge.ephemera$currentSubmitIndex() - 1L;
		}
		GlStateManager._disableScissorTest();
		GlStateManager._colorMask(15);
		if (GlDxgiAsyncPresenter.tryBlitAndQueue(
			this.windowHandle,
			glTex,
			glTex.glId(),
			textureView.getWidth(0),
			textureView.getHeight(0),
			this.swapchainWidth,
			this.swapchainHeight,
			true,
			false,
			priorSubmitIdx,
			EphemeraPacerRuntime.needsDxgiPromptDisplay(mc)
		)) {
			if (glBridge != null) {
				glBridge.ephemera$markSubmitCompletedThrough(GlDxgiAsyncPresenter.completedPriorSubmitIndex());
			}
			this.ephemera$dxgiPresentedThisFrame = true;
			ci.cancel();
		} else {
			if (GlDxgiAsyncPresenter.needsDrainForNative()) {
				GlDxgiAsyncPresenter.hideAndDrain();
			} else {
				GlDxgiAsyncPresenter.noteNativeFrame();
			}
		}
	}

	@Inject(method = "present", at = @At("HEAD"), cancellable = true)
	private void ephemera$asyncDxgiPresent(CallbackInfo ci) {
		ephemera$swapStart = ephemera$sampleNative ? System.nanoTime() : 0L;
		ephemera$sampleNative = false;
		if (this.ephemera$dxgiPresentedThisFrame) {
			this.ephemera$dxgiPresentedThisFrame = false;
			ci.cancel();
		}
	}

	@Inject(method = "present", at = @At("TAIL"))
	private void ephemera$hideDxgiAfterWglSwap(CallbackInfo ci) {
		if (ephemera$swapStart != 0L) {
			long now = System.nanoTime();
			if (ephemera$trial.observe(now, now - ephemera$swapStart)) {
				ephemera$trial.reset();
				GlDxgiAsyncPresenter.qualifyAutoTrial();
			}
			ephemera$swapStart = 0L;
		}
		// Stock WGL SwapBuffers just updated the parent window; now drain and hide DXGI child cleanly (zero flash).
		if (GlDxgiAsyncPresenter.needsDrainForNative()) {
			GlDxgiAsyncPresenter.hideAndDrain();
		} else {
			GlDxgiAsyncPresenter.noteNativeFrame();
		}
	}

	@Unique
	private static boolean ephemera$isExclusiveFullscreen() {
		if (Win32DisplayRuntime.isBorderlessActive()) {
			return false;
		}
		Minecraft mc = Minecraft.getInstance();
		return mc != null && (Object) mc.getWindow() instanceof BorderlessFlipWindow window
			&& window.ephemera$isExclusiveFullscreen();
	}

	@Inject(method = "close", at = @At("HEAD"))
	private void ephemera$destroyDxgiPresenter(CallbackInfo ci) {
		this.ephemera$dxgiPresentedThisFrame = false;
		GlDxgiAsyncPresenter.destroy();
	}
}
