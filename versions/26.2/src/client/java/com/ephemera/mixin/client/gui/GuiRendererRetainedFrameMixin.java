package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiFeatures;
import com.ephemera.render.gui.GuiItemBatchAccess;
import com.ephemera.render.gui.GuiRetainedFrameCache;
import com.ephemera.render.gui.GuiRetainedFrameInvalidator;
import com.ephemera.render.gui.HudPacer;
import com.ephemera.render.gui.StagedVertexBufferRetainAccess;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.List;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.render.GuiItemAtlas;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.state.WindowRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Retains uploaded {@link StagedVertexBuffer} GPU buffers and {@code draws} across consecutive
 * frames whenever the freshly extracted {@link GuiRenderState} matches the previous frame
 * bit-for-bit, skipping {@code GuiRenderer.prepare()} and {@code vertexBuffer.upload()} while
 * keeping {@code Gui.extractRenderState()}, Aurora's glass/post-effect hook at {@code prepare()},
 * Iris's {@code render()} wrapper, MC 26.3's {@code resizeAllAutoStorageIndexBuffers()}, and
 * {@code GuiRendererTextBatchMixin}'s {@code renderState.reset()} hook intact.
 */
@Mixin(GuiRenderer.class)
abstract class GuiRendererRetainedFrameMixin {
	@Shadow @Final private GuiRenderState renderState;
	@Shadow @Final private List<?> draws;
	@Shadow @Final private StagedVertexBuffer vertexBuffer;
	@Shadow @Final private Map<Object, ?> oversizedItemRenderers;
	@Shadow private GuiItemAtlas itemAtlas;
	@Shadow private int firstDrawIndexAfterBlur;

	@Shadow protected abstract void clearUnusedOversizedItemRenderers();

	@Unique private final GuiRetainedFrameCache ephemera$retainedCache = new GuiRetainedFrameCache();
	@Unique private boolean ephemera$retained;
	@Unique private boolean ephemera$hitThisFrame;
	@Unique private boolean ephemera$retainThisFrame;
	@Unique private final GuiRetainedFrameCache.Backoff ephemera$backoff = new GuiRetainedFrameCache.Backoff();

	@Unique
	private void ephemera$flushRetained() {
		if (this.ephemera$retained) {
			this.ephemera$retained = false;
			this.vertexBuffer.endDraw();
			this.vertexBuffer.endFrame();
			this.draws.clear();
			this.firstDrawIndexAfterBlur = Integer.MAX_VALUE;
			this.clearUnusedOversizedItemRenderers();
		}
		this.ephemera$retainedCache.invalidate();
	}

	@WrapOperation(
		method = "render",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/render/GuiRenderer;prepare()V")
	)
	private void ephemera$replayOrPrepare(GuiRenderer self, Operation<Void> original) {
		this.ephemera$hitThisFrame = false;
		this.ephemera$retainThisFrame = false;
		if (HudPacer.reusing()) {
			if (this.ephemera$retained && HudPacer.usable()
					&& GuiRetainedFrameCache.drawsLive(this.draws, this.vertexBuffer)) {
				this.ephemera$hitThisFrame = true;
				return;
			}
			HudPacer.extractLate();
		}
		if (HudPacer.wantsKeep()) {
			ephemera$prepareAndKeep(self, original);
			return;
		}
		GuiFeatures features = GuiFeatures.get();
		boolean enabled = features.hudFrameCache
			&& features.layerIndexing
			&& this.vertexBuffer instanceof StagedVertexBufferRetainAccess
			&& RenderSystem.isOnRenderThread()
			&& !SharedConstants.DEBUG_SHUFFLE_UI_RENDERING_ORDER
			&& this.renderState.panoramaRenderState == null
			&& this.oversizedItemRenderers.isEmpty();

		if (enabled && this.ephemera$backoff.isPaused()) {
			enabled = false;
		}

		if (enabled && this.ephemera$retained) {
			WindowRenderState win = Minecraft.getInstance().gameRenderer.gameRenderState().windowRenderState;
			GuiItemBatchAccess batch = features.glintRateLimit && itemAtlas instanceof GuiItemBatchAccess access ? access : null;
			if (batch != null) batch.ephemera$beginItems();
			try {
				if (this.ephemera$retainedCache.matches(
						this.renderState, this.itemAtlas, this.draws, this.vertexBuffer, win, features)) {
					this.ephemera$hitThisFrame = true;
					this.ephemera$backoff.recordHit();
					return;
				}
			} finally {
				if (batch != null) batch.ephemera$endItems();
			}
		}
		// Any enabled non-hit frame is a miss: a failed match, and also frames with nothing retained
		// because the last capture() or finishCaptureAfterPrepare() failed (PiP screens such as the
		// inventory). Back off for 2 s when >75% of frames miss, avoiding match+capture overhead spikes.
		if (enabled && this.ephemera$backoff.recordMiss()) {
			enabled = false;
		}

		// Miss: fence and release any previously retained GPU buffers before rebuilding.
		ephemera$flushRetained();

		boolean candidate = false;
		if (enabled) {
			WindowRenderState win = Minecraft.getInstance().gameRenderer.gameRenderState().windowRenderState;
			candidate = this.ephemera$retainedCache.capture(this.renderState, this.itemAtlas, win, features);
			if (candidate) {
				this.ephemera$retainedCache.beginSlotRecording();
			}
		}
		try {
			original.call(self);
		} catch (Throwable t) {
			this.ephemera$retainedCache.invalidate();
			throw t;
		} finally {
			this.ephemera$retainedCache.endSlotRecording();
		}
		if (candidate && this.oversizedItemRenderers.isEmpty() && !this.draws.isEmpty()) {
			this.ephemera$retainThisFrame = this.ephemera$retainedCache.finishCaptureAfterPrepare(this.itemAtlas);
		} else if (candidate) {
			// Non-candidate frames are already invalid (flushRetained, or capture() rejected the frame).
			this.ephemera$retainedCache.invalidate();
		}
	}

	/** Builds the HUD normally and keeps its vertices until the pacer asks for a new one. */
	@Unique
	private void ephemera$prepareAndKeep(GuiRenderer self, Operation<Void> original) {
		ephemera$flushRetained();
		HudPacer.kept(false);
		boolean keep = this.vertexBuffer instanceof StagedVertexBufferRetainAccess
			&& RenderSystem.isOnRenderThread()
			&& !SharedConstants.DEBUG_SHUFFLE_UI_RENDERING_ORDER
			&& this.renderState.panoramaRenderState == null
			&& this.oversizedItemRenderers.isEmpty();
		original.call(self);
		this.ephemera$retainThisFrame = keep && !this.draws.isEmpty() && this.oversizedItemRenderers.isEmpty();
	}

	@WrapOperation(
		method = "render",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/StagedVertexBuffer;upload()V")
	)
	private void ephemera$skipUploadOnHit(StagedVertexBuffer vb, Operation<Void> original) {
		if (this.ephemera$hitThisFrame) {
			return;
		}
		original.call(vb);
		if (this.ephemera$retainThisFrame) {
			if (vb instanceof StagedVertexBufferRetainAccess access && access.ephemera$hasLiveUploadedBuffer()) {
				// Mark retained immediately after upload succeeds so even an exception inside draw()
				// is cleanly flushed on the next frame, and fence the staging pool right away.
				this.ephemera$retained = true;
				access.ephemera$endStagingFrame();
				HudPacer.kept(true);
			} else {
				this.ephemera$retainThisFrame = false;
				this.ephemera$retainedCache.invalidate();
			}
		}
	}

	@WrapOperation(
		method = "render",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/StagedVertexBuffer;endDraw()V")
	)
	private void ephemera$keepDrawOnRetain(StagedVertexBuffer vb, Operation<Void> original) {
		if (!this.ephemera$hitThisFrame && !this.ephemera$retainThisFrame) {
			original.call(vb);
		}
	}

	@WrapOperation(
		method = "render",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/StagedVertexBuffer;endFrame()V")
	)
	private void ephemera$keepBuffersOnRetain(StagedVertexBuffer vb, Operation<Void> original) {
		if (!this.ephemera$hitThisFrame && !this.ephemera$retainThisFrame) {
			original.call(vb);
		}
	}

	@WrapOperation(
		method = "render",
		at = @At(value = "INVOKE", target = "Ljava/util/List;clear()V")
	)
	private void ephemera$keepDrawListOnRetain(List<?> list, Operation<Void> original) {
		if (list == this.draws && (this.ephemera$hitThisFrame || this.ephemera$retainThisFrame)) {
			return;
		}
		original.call(list);
	}

	@WrapOperation(
		method = "render",
		at = @At(value = "FIELD", target = "Lnet/minecraft/client/gui/render/GuiRenderer;firstDrawIndexAfterBlur:I", opcode = 181 /* PUTFIELD */)
	)
	private void ephemera$keepBlurSplitOnRetain(GuiRenderer self, int value, Operation<Void> original) {
		if (!this.ephemera$hitThisFrame && !this.ephemera$retainThisFrame) {
			original.call(self, value);
		}
	}

	@WrapOperation(
		method = "render",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/render/GuiRenderer;clearUnusedOversizedItemRenderers()V")
	)
	private void ephemera$commitRetainState(GuiRenderer self, Operation<Void> original) {
		if (this.ephemera$hitThisFrame || this.ephemera$retainThisFrame) {
			this.ephemera$retained = true;
			this.ephemera$hitThisFrame = false;
			this.ephemera$retainThisFrame = false;
			return;
		}
		original.call(self);
	}

	@Inject(method = "invalidateItemAtlas", at = @At("HEAD"))
	private void ephemera$flushOnAtlasInvalidate(CallbackInfo ci) {
		GuiRetainedFrameInvalidator.bump();
		ephemera$flushRetained();
	}

	@Inject(method = "close", at = @At("HEAD"))
	private void ephemera$flushOnClose(CallbackInfo ci) {
		HudPacer.forget();
		this.ephemera$retained = false;
		this.ephemera$hitThisFrame = false;
		this.ephemera$retainThisFrame = false;
		this.ephemera$retainedCache.invalidate();
	}
}
