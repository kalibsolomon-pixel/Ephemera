package com.ephemera.mixin.client.backend;

import com.ephemera.core.render.GlVendor;
import com.ephemera.core.render.SubmitDepth;
import com.ephemera.render.backend.DispatchSettings;
import com.ephemera.render.backend.GlFrameWait;
import com.ephemera.render.backend.GlEncoderBridge;
import com.ephemera.render.backend.GlSharedFence;
import com.ephemera.render.backend.GlStateCache;
import com.ephemera.render.backend.GlTextureMipState;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.ephemera.render.backend.GlPassReuse;
import com.mojang.renderpearl.backend.opengl.GlCommandEncoder;
import com.mojang.renderpearl.backend.opengl.GlDevice;
import com.mojang.renderpearl.backend.opengl.GlRenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.ScissorState;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import com.mojang.renderpearl.backend.opengl.GlTexture;
import com.mojang.renderpearl.backend.opengl.GlTransientMemory;
import java.util.Arrays;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.system.Platform;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import static org.lwjgl.opengl.GL31C.GL_UNIFORM_BUFFER;
import static org.lwjgl.opengl.GL32C.GL_SYNC_FLUSH_COMMANDS_BIT;
import static org.lwjgl.opengl.GL32C.GL_TIMEOUT_EXPIRED;
import static org.lwjgl.opengl.GL32C.GL_WAIT_FAILED;
import static org.lwjgl.opengl.GL40C.GL_DRAW_INDIRECT_BUFFER;

/**
 * 26.3 OpenGL command-encoder state cache, shared per-submit fences,
 * fence-poll coalescing, and per-encoder default {@code ScissorState} reuse.
 */
@Mixin(targets = "com.mojang.renderpearl.backend.opengl.GlCommandEncoder")
abstract class GlCommandEncoderMixin implements GlEncoderBridge {
	@Shadow @Final private long[] fences;
	@Shadow @Final private GlTransientMemory transientMemory;
	@Shadow private long currentSubmitIndex;
	@Unique private static final long EPHEMERA$ZERO_POLL_COALESCE_NS = 50_000L;
	@Unique private static final boolean EPHEMERA$DEFER_RETIREMENT = !"false".equalsIgnoreCase(System.getProperty("ephemera.gl.deferWait"));
	// One entry per fence slot; GlSubmitDepthMixin can grow the ring to SubmitDepth.MAX.
	@Unique private final long[] ephemera$zeroPollChecked = new long[SubmitDepth.MAX];
	@Unique private final long[] ephemera$zeroPollNs = new long[SubmitDepth.MAX];
	@Unique private boolean ephemera$deferRetirementArmed;
	@Unique private boolean ephemera$hasDeferredRetirement;
	@Unique private long ephemera$deferredWaitIndex;
	@Unique private long ephemera$externallyCompletedSubmit = -1L;
	@Unique private long ephemera$cachedFenceSubmitIndex = -1L;
	@Unique private GlSharedFence ephemera$cachedFence;
	@Unique private GlFrameWait ephemera$frameWait;
	@Unique private static long ephemera$mipGeneration;
	@Unique private static boolean ephemera$previouslyEnabled;
	@Unique private boolean ephemera$setupDispatch;
	@Unique private int ephemera$openPasses;
	@Unique private GlRenderPass ephemera$activePass;
	@Unique private GlRenderPass ephemera$parkedPass;
	@Unique private boolean ephemera$hadOpenPass;
	@Unique private ScissorState ephemera$lentDefaultScissor;

	@Inject(method = "<init>", at = @At("TAIL"))
	private void ephemera$resetDispatchCache(CallbackInfo ci) {
		Arrays.fill(ephemera$zeroPollChecked, -1L);
		if (Platform.get() == Platform.WINDOWS && GlVendor.isAmdOrAtiVendor(GL11C.glGetString(GL11C.GL_VENDOR))) {
			ephemera$frameWait = new GlFrameWait(GL33C::glClientWaitSync, System::nanoTime);
		}
		GlStateCache.invalidateAll();
		ephemera$observeDispatch(DispatchSettings.refreshGlDispatch());
	}

	@Inject(method = "close", at = @At("HEAD"))
	private void ephemera$deletePendingFencesOnClose(CallbackInfo ci) {
		ephemera$deferRetirementArmed = false;
		ephemera$hasDeferredRetirement = false;
		ephemera$externallyCompletedSubmit = -1L;
		this.ephemera$cachedFence = null;
		this.ephemera$cachedFenceSubmitIndex = -1L;
		this.ephemera$parkedPass = null;
		this.ephemera$activePass = null;
		this.ephemera$lentDefaultScissor = null;
		this.ephemera$openPasses = 0;
		for (int i = 0; i < this.fences.length; i++) {
			long f = this.fences[i];
			if (f != 0L) {
				GL33C.glDeleteSync(f);
				this.fences[i] = 0L;
			}
		}
	}

	@Override
	public void ephemera$armDeferredRetirement() {
		if (EPHEMERA$DEFER_RETIREMENT && RenderSystem.isOnRenderThread()) {
			ephemera$deferRetirementArmed = true;
		}
	}

	@Override
	public void ephemera$drainDeferredRetirement() {
		ephemera$deferRetirementArmed = false;
		ephemera$finishPendingRetirement();
	}

	@Unique
	private void ephemera$finishPendingRetirement() {
		if (!ephemera$hasDeferredRetirement) {
			return;
		}
		ephemera$hasDeferredRetirement = false;
		long waitIdx = ephemera$deferredWaitIndex;
		if (!awaitSubmit(waitIdx, -1L)) {
			throw new IllegalStateException("Failed to wait for frame completion");
		}
		transientMemory.rotate();
	}

	@Override
	public void ephemera$flushBeforeExternalPresent() {
		if (ephemera$hasDeferredRetirement) {
			ephemera$drainDeferredRetirement();
		}
	}

	@Override
	public long ephemera$currentSubmitIndex() {
		return this.currentSubmitIndex;
	}

	@Override
	public void ephemera$markSubmitCompletedThrough(long submitIndex) {
		if (submitIndex < this.currentSubmitIndex && submitIndex > this.ephemera$externallyCompletedSubmit) {
			this.ephemera$externallyCompletedSubmit = submitIndex;
		}
	}

	@Inject(method = "submit", at = @At("HEAD"))
	private void ephemera$checkDispatchAtSubmit(CallbackInfo ci) {
		ephemera$finishPendingRetirement();
		Arrays.fill(ephemera$zeroPollChecked, -1L);
		GlStateCache.invalidateAll();
		ephemera$observeDispatch(DispatchSettings.refreshGlDispatch());
	}

	@WrapOperation(
		method = "submit",
		at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/opengl/GlCommandEncoder;awaitSubmit(JJ)Z")
	)
	private boolean ephemera$deferMandatoryWaitInSubmit(GlCommandEncoder self, long submitIndex, long timeoutNs,
														Operation<Boolean> original) {
		if (ephemera$deferRetirementArmed && (timeoutNs == -1L || timeoutNs == Long.MAX_VALUE)) {
			ephemera$deferRetirementArmed = false;
			ephemera$hasDeferredRetirement = true;
			ephemera$deferredWaitIndex = submitIndex;
			return true;
		}
		ephemera$deferRetirementArmed = false;
		return original.call(self, submitIndex, timeoutNs);
	}

	@WrapOperation(
		method = "submit",
		at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/opengl/GlTransientMemory;rotate()V")
	)
	private void ephemera$deferRotateWithWait(GlTransientMemory memory, Operation<Void> original) {
		if (ephemera$hasDeferredRetirement) {
			return;
		}
		original.call(memory);
	}

	@Inject(method = "transientMemory", at = @At("HEAD"), require = 0)
	private void ephemera$drainBeforeTransientMemory(CallbackInfoReturnable<?> cir) {
		if (ephemera$hasDeferredRetirement) {
			ephemera$drainDeferredRetirement();
		}
	}

	@Inject(
		method = {
			"writeToBuffer", "copyToBuffer", "writeToTexture",
			"copyBufferToTexture", "copyTextureToBuffer", "copyTextureToTexture",
			"clearColorTexture", "clearDepthTexture", "clearColorAndDepthTextures", "presentTexture", "writeTimestamp"
		},
		at = @At("HEAD"),
		require = 0
	)
	private void ephemera$drainBeforeResourceUse(CallbackInfo ci) {
		if (ephemera$hasDeferredRetirement) {
			ephemera$drainDeferredRetirement();
		}
	}

	@Override
	public boolean ephemera$awaitSubmit(long submitIndex, long timeoutNs) {
		return awaitSubmit(submitIndex, timeoutNs);
	}

	/**
	 * @author Ephemera
	 * @reason Shares one {@link GlSharedFence} per {@code currentSubmitIndex} on the render thread.
	 */
	@Overwrite
	public GpuFence createFence() {
		long idx = this.currentSubmitIndex;
		if (RenderSystem.isOnRenderThread()) {
			GlSharedFence cached = this.ephemera$cachedFence;
			if (cached != null && this.ephemera$cachedFenceSubmitIndex == idx) {
				return cached;
			}
			GlSharedFence fresh = new GlSharedFence(this, idx);
			this.ephemera$cachedFence = fresh;
			this.ephemera$cachedFenceSubmitIndex = idx;
			return fresh;
		}
		return new GlSharedFence(this, idx);
	}

	/**
	 * Also reset and refresh live shader ownership per pass: mods that set raw GL state or
	 * activate an Iris shader pack between passes take effect before the first draw, and the
	 * per-encoder pass-open tracking feeds the scissor reuse guard below.
	 *
	 * <p>26.3's frontend {@code FrontendCommandEncoder} throws "Close the existing render pass
	 * before creating a new one!" while {@code isInRenderPass} is set, so passes on one frontend
	 * encoder never overlap: by the time this backend method runs, the previous pass has run
	 * {@code submitRenderPass} and its lent default {@code ScissorState} is dead. A second frontend
	 * encoder sharing this backend instance sets {@code ephemera$hadOpenPass}, which forces the
	 * scissor redirect below to fall back to fresh allocations for the whole overlapping stretch.
	 */
	@Inject(method = "createRenderPass", at = @At("HEAD"))
	private void ephemera$invalidateCacheAtPass(CallbackInfoReturnable<?> cir) {
		if (ephemera$hasDeferredRetirement) {
			ephemera$drainDeferredRetirement();
		}
		ephemera$hadOpenPass = ephemera$openPasses != 0;
		if (ephemera$hadOpenPass) ephemera$activePass = null;
		GlStateCache.invalidateAll();
		ephemera$observeDispatch(DispatchSettings.refreshGlDispatch());
	}

	@Inject(method = "createRenderPass", at = @At("RETURN"))
	private void ephemera$markPassOpened(CallbackInfoReturnable<?> cir) {
		ephemera$openPasses++;
	}

	/**
	 * Replaces {@code createRenderPass}'s per-pass {@code new ScissorState()} — the
	 * {@code GlRenderPass.defaultScissorState}, the remaining half of OpenGL's scissor state churn —
	 * with a per-encoder reusable instance. Vanilla immediately overwrites every field via
	 * {@code enable(renderArea)} right after allocation, and afterwards the state is read-only
	 * (read back by the constructor's {@code setFrom} and by {@code disableScissor}), so reuse is
	 * exact. The previous owner cannot observe the reuse: {@code ephemera$hadOpenPass} is only
	 * false when its pass already ran {@code submitRenderPass}.
	 */
	@Redirect(method = "createRenderPass",
		at = @At(value = "NEW", target = "Lcom/mojang/blaze3d/systems/ScissorState;"))
	private ScissorState ephemera$reuseDefaultScissor() {
		if (!ephemera$hadOpenPass && DispatchSettings.glDispatch() && RenderSystem.isOnRenderThread()) {
			ScissorState state = ephemera$lentDefaultScissor;
			if (state == null) {
				state = new ScissorState();
				ephemera$lentDefaultScissor = state;
			}
			return state;
		}
		// Overlapping open passes (a second frontend encoder sharing this backend): hand out
		// a private instance and drop the stale lend so it is never lent to two live passes.
		ephemera$lentDefaultScissor = null;
		return new ScissorState();
	}

	// Only recycle private backends. Discard the loan on overlapping frontend encoders.
	@Redirect(method = "createRenderPass",
		at = @At(value = "NEW", target = "com/mojang/renderpearl/backend/opengl/GlRenderPass"))
	private GlRenderPass ephemera$borrowPass(GlCommandEncoder encoder, GlDevice device,
			int colors, ScissorState scissor) {
		if (ephemera$hadOpenPass || !GlPassReuse.ENABLED || !DispatchSettings.glDispatch()
				|| !RenderSystem.isOnRenderThread()) {
			return new GlRenderPass(encoder, device, colors, scissor);
		}
		GlRenderPass pass = ephemera$parkedPass;
		ephemera$parkedPass = null;
		if ((Object) pass instanceof GlPassReuse reusable) {
			reusable.ephemera$begin(colors, scissor);
		} else {
			pass = new GlRenderPass(encoder, device, colors, scissor);
		}
		ephemera$activePass = pass;
		return pass;
	}

	@Inject(method = "submitRenderPass", at = @At("TAIL"))
	private void ephemera$onSubmitRenderPass(CallbackInfo ci) {
		GlRenderPass pass = ephemera$activePass;
		ephemera$activePass = null;
		if (ephemera$openPasses > 0 && --ephemera$openPasses == 0 && (Object) pass instanceof GlPassReuse reusable) {
			reusable.ephemera$clear();
			ephemera$parkedPass = pass;
		}
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates per-poll {@code CallbackInfoReturnable} allocations (~5 MB / 6s during
	 *         chunk streaming) while preserving exact vanilla fence semantics and coalescing
	 *         zero-timeout polls within {@link #EPHEMERA$ZERO_POLL_COALESCE_NS}.
	 */
	@Overwrite
	public boolean awaitSubmit(long submitIndex, long timeoutNs) {
		if (GlSharedFence.retired(currentSubmitIndex, submitIndex, fences.length)) {
			return true;
		}
		if (submitIndex >= currentSubmitIndex) {
			if (timeoutNs == 0L) {
				return false;
			}
			throw new IllegalStateException("Cannot wait on a fence for the current submit");
		}
		int slot = (int) (submitIndex % fences.length);
		long fence = fences[slot];
		if (fence == 0L) {
			return true;
		}
		if (submitIndex <= ephemera$externallyCompletedSubmit) {
			GL33C.glDeleteSync(fence);
			fences[slot] = 0L;
			return true;
		}
		boolean coalesceZero = timeoutNs == 0L && DispatchSettings.glDispatch();
		long now = 0L;
		if (coalesceZero) {
			now = System.nanoTime();
			if (ephemera$zeroPollChecked[slot] == currentSubmitIndex
					&& now - ephemera$zeroPollNs[slot] < EPHEMERA$ZERO_POLL_COALESCE_NS) {
				return false;
			}
		}
		int status = timeoutNs == -1L && ephemera$frameWait != null
				&& GlFrameWait.eligible(currentSubmitIndex, submitIndex, timeoutNs, EphemeraPacerRuntime.allowGlFrameProbe())
			? ephemera$frameWait.await(fence, timeoutNs)
			: GL33C.glClientWaitSync(fence, GL_SYNC_FLUSH_COMMANDS_BIT, timeoutNs);
		if (status == GL_TIMEOUT_EXPIRED) {
			if (coalesceZero) {
				ephemera$zeroPollChecked[slot] = currentSubmitIndex;
				ephemera$zeroPollNs[slot] = now;
			}
			return false;
		}
		if (status == GL_WAIT_FAILED) {
			throw new IllegalStateException("Failed to wait for frame completion: " + GlStateManager._getError());
		}
		GL33C.glDeleteSync(fence);
		fences[slot] = 0L;
		return true;
	}

	/**
	 * Invalidates cached GL state only when dispatch caching toggles. Disabled-mode sampler binds
	 * bypass {@link GlStateCache}, so the cache must also be reset when caching resumes.
	 */
	@Unique
	private void ephemera$observeDispatch(boolean enabled) {
		ephemera$setupDispatch = enabled;
		if (enabled != ephemera$previouslyEnabled) {
			if (!enabled) {
				ephemera$mipGeneration++;
			}
			GlStateCache.invalidateAll();
		}
		ephemera$previouslyEnabled = enabled;
	}

	@Unique
	private boolean ephemera$isSetupDispatchActive() {
		boolean enabled = ephemera$setupDispatch && DispatchSettings.glDispatch();
		if (enabled != ephemera$previouslyEnabled) {
			ephemera$observeDispatch(enabled);
		}
		return enabled;
	}

	@WrapOperation(method = "setupDraw", at = @At(value = "INVOKE",
		target = "Lorg/lwjgl/opengl/GL33C;glBindBufferRange(IIIJJ)V"))
	private void ephemera$bindSetupUniformBuffer(int target, int binding, int handle, long offset, long length,
			Operation<Void> original) {
		if (target == GL_UNIFORM_BUFFER) {
			if (ephemera$isSetupDispatchActive()) {
				GlStateCache.bindUniformBufferRange(binding, handle, offset, length);
				return;
			}
			GlStateCache.invalidateUniformBinding(binding);
		}
		original.call(target, binding, handle, offset, length);
	}

	@WrapOperation(method = "setupDraw", at = @At(value = "INVOKE",
		target = "Lorg/lwjgl/opengl/GL33C;glBindSampler(II)V"))
	private void ephemera$bindSampler(int unit, int sampler, Operation<Void> original) {
		if (ephemera$isSetupDispatchActive()) {
			GlStateCache.bindSampler(unit, sampler);
		} else {
			original.call(unit, sampler);
		}
	}

	@WrapOperation(method = "setupDraw", at = @At(value = "INVOKE",
		target = "Lcom/mojang/renderpearl/backend/opengl/GlStateManager;_texParameter(III)V"), require = 2)
	private void ephemera$setMipParameter(int target, int parameter, int level, Operation<Void> original,
			@Local GlTexture texture) {
		if (ephemera$isSetupDispatchActive() && texture instanceof GlTextureMipState state) {
			long generation = ephemera$mipGeneration;
			if (!state.ephemera$hasMipParameter(parameter, level, generation)) {
				original.call(target, parameter, level);
				state.ephemera$recordMipParameter(parameter, level, generation);
			}
		} else {
			original.call(target, parameter, level);
		}
	}

	@WrapOperation(method = "executeDrawIndirect", at = @At(value = "INVOKE",
		target = "Lcom/mojang/renderpearl/backend/opengl/GlStateManager;_glBindBuffer(II)V"), require = 1)
	private void ephemera$bindDrawIndirectBuffer(int target, int handle, Operation<Void> original) {
		if (target == GL_DRAW_INDIRECT_BUFFER && DispatchSettings.glDispatch()) {
			GlStateCache.bindDrawIndirectBuffer(handle);
		} else {
			if (target == GL_DRAW_INDIRECT_BUFFER) {
				GlStateCache.invalidateDrawIndirect();
			}
			original.call(target, handle);
		}
	}

	@Redirect(method = "setupDraw", at = @At(value = "INVOKE",
		target = "Lcom/mojang/renderpearl/backend/opengl/GlProgram;getUniform(I)Lcom/mojang/renderpearl/backend/opengl/Uniform;"))
	private com.mojang.renderpearl.backend.opengl.Uniform ephemera$lookupBinding(
			com.mojang.renderpearl.backend.opengl.GlProgram program, int binding) {
		if (ephemera$isSetupDispatchActive() && program instanceof com.ephemera.render.backend.GlProgramSlots slots) {
			var entries = slots.ephemera$bindingSlots();
			if (entries != null && binding >= 0 && binding < entries.length) return entries[binding];
		}
		return program.getUniform(binding);
	}
}
