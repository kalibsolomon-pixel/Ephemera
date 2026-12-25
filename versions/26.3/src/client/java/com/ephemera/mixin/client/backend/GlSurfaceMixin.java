package com.ephemera.mixin.client.backend;

import com.ephemera.platform.BorderlessFlipWindow;
import com.ephemera.platform.Win32DisplayRuntime;
import com.ephemera.render.backend.GlDxgiAsyncPresenter;
import com.ephemera.render.backend.GlEncoderBridge;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.CommandEncoderBackend;
import com.mojang.renderpearl.backend.opengl.GlDevice;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import com.mojang.renderpearl.backend.opengl.GlSurface;
import com.mojang.renderpearl.backend.opengl.GlTexture;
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
 * fallback to SDL3 {@code SDL_GL_SwapWindow} for VSync, capped FPS, pause/title screens,
 * capture, or unsupported drivers) and notifies {@link EphemeraPacerRuntime} on surface
 * reconfiguration.
 */
@Mixin(GlSurface.class)
abstract class GlSurfaceMixin {
	@Shadow @Final private GlDevice device;
	@Shadow @Final private long windowHandle;
	@Shadow private int swapchainWidth;
	@Shadow private int swapchainHeight;

	@Unique private boolean ephemera$uncappedMode;
	@Unique private boolean ephemera$dxgiPresentedThisFrame;

	@Inject(method = "configure", at = @At("RETURN"))
	private void ephemera$noteConfigure(GpuSurface.Configuration config, CallbackInfo ci) {
		EphemeraPacerRuntime.onSurfaceConfigured();
		boolean uncapped = config != null && config.presentMode() != GpuSurface.PresentMode.FIFO;
		this.ephemera$uncappedMode = uncapped;
		if (!uncapped) {
			GlDxgiAsyncPresenter.hideAndDrain();
		}
	}

	@Inject(method = "blitFromTexture", at = @At("HEAD"), cancellable = true)
	private void ephemera$asyncDxgiBlit(CommandEncoderBackend encoder, GpuTextureView textureView, CallbackInfo ci) {
		this.ephemera$dxgiPresentedThisFrame = false;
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
			if (GlDxgiAsyncPresenter.needsDrainForNative()) {
				GlDxgiAsyncPresenter.hideAndDrain();
			} else {
				GlDxgiAsyncPresenter.noteNativeFrame();
			}
			return;
		}
		if (ephemera$isExclusiveFullscreen()) {
			if (GlDxgiAsyncPresenter.needsDrainForNative()) {
				GlDxgiAsyncPresenter.hideAndDrain();
			} else {
				GlDxgiAsyncPresenter.noteNativeFrame();
			}
			return;
		}
		// RenderPearl's GlCommandEncoder.presentTexture calls device.makeCurrent(windowHandle);
		// ensure the window's GL context is current before performing external DXGI blits.
		this.device.makeCurrent(this.windowHandle);
		GlEncoderBridge glBridge = null;
		long priorSubmitIdx = 0L;
		if (encoder instanceof GlEncoderBridge bridge) {
			glBridge = bridge;
			bridge.ephemera$flushBeforeExternalPresent();
			priorSubmitIdx = bridge.ephemera$currentSubmitIndex() - 1L;
		}
		GlStateManager._disableScissorTest();
		GlStateManager._viewport(0, 0, textureView.getWidth(0), textureView.getHeight(0));
		GlStateManager._depthMask(true);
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
		if (this.ephemera$dxgiPresentedThisFrame) {
			this.ephemera$dxgiPresentedThisFrame = false;
			ci.cancel();
		}
	}

	@Inject(method = "present", at = @At("TAIL"))
	private void ephemera$hideDxgiAfterSdlSwap(CallbackInfo ci) {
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
