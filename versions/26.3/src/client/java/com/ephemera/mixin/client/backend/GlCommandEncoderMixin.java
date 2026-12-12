package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.DispatchSettings;
import com.ephemera.render.backend.GlStateCache;
import com.ephemera.render.backend.GlTextureMipState;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.ScissorState;
import com.mojang.renderpearl.backend.opengl.GlStateManager;
import com.mojang.renderpearl.backend.opengl.GlTexture;
import org.lwjgl.opengl.GL33C;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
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
 * 26.3 OpenGL command-encoder state cache, fence-poll coalescing, and per-encoder default
 * {@code ScissorState} reuse.
 * Hooks 26.3's refactored {@code setupDraw(GlRenderPass)} and {@code executeDrawIndirect}
 * methods to elide redundant UBO range binds, sampler binds, texture mip-level parameters,
 * draw-indirect buffer binds, and zero-timeout fence polls, and replaces
 * {@code createRenderPass}'s per-pass {@code new ScissorState()} with a per-encoder reusable
 * instance.
 */
@Mixin(targets = "com.mojang.renderpearl.backend.opengl.GlCommandEncoder")
abstract class GlCommandEncoderMixin {
	@Shadow @Final private long[] fences;
	@Shadow private long currentSubmitIndex;
	@Unique private static final long EPHEMERA$ZERO_POLL_COALESCE_NS = 50_000L;
	@Unique private final long[] ephemera$zeroPollChecked = {-1L, -1L};
	@Unique private final long[] ephemera$zeroPollNs = {0L, 0L};
	@Unique private static long ephemera$mipGeneration;
	@Unique private static boolean ephemera$previouslyEnabled;
	@Unique private boolean ephemera$setupDispatch;
	@Unique private boolean ephemera$passOpen;
	@Unique private boolean ephemera$hadOpenPass;
	@Unique private ScissorState ephemera$lentDefaultScissor;

	@Inject(method = "<init>", at = @At("TAIL"))
	private void ephemera$resetDispatchCache(CallbackInfo ci) {
		GlStateCache.invalidateAll();
		ephemera$observeDispatch(DispatchSettings.refreshGlDispatch());
	}

	@Inject(method = "submit", at = @At("HEAD"))
	private void ephemera$checkDispatchAtSubmit(CallbackInfo ci) {
		ephemera$zeroPollChecked[0] = -1L;
		ephemera$zeroPollChecked[1] = -1L;
		GlStateCache.invalidateAll();
		ephemera$observeDispatch(DispatchSettings.refreshGlDispatch());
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
		ephemera$hadOpenPass = ephemera$passOpen;
		ephemera$passOpen = true;
		GlStateCache.invalidateAll();
		ephemera$observeDispatch(DispatchSettings.refreshGlDispatch());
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

	@Inject(method = "submitRenderPass", at = @At("HEAD"))
	private void ephemera$onSubmitRenderPass(CallbackInfo ci) {
		ephemera$passOpen = false;
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates per-poll {@code CallbackInfoReturnable} allocations (~5 MB / 6s during
	 *         chunk streaming) while preserving exact vanilla fence semantics and coalescing
	 *         zero-timeout polls within {@link #EPHEMERA$ZERO_POLL_COALESCE_NS}.
	 */
	@org.spongepowered.asm.mixin.Overwrite
	public boolean awaitSubmit(long submitIndex, long timeoutNs) {
		if (currentSubmitIndex > submitIndex + 2L) {
			return true;
		}
		if (submitIndex == currentSubmitIndex) {
			if (timeoutNs == 0L) {
				return false;
			}
			throw new IllegalStateException("Cannot wait on a fence for the current submit");
		}
		if (submitIndex > currentSubmitIndex && timeoutNs == 0L && DispatchSettings.glDispatch()) {
			return false;
		}
		int slot = (int) (submitIndex % 2L);
		long fence = fences[slot];
		if (fence == 0L) {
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
		int status = GlStateManager._glClientWaitSync(fence, GL_SYNC_FLUSH_COMMANDS_BIT, timeoutNs);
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
		GL33C.glDeleteSync(fences[slot]);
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
}
