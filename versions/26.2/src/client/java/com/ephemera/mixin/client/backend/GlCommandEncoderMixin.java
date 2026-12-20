package com.ephemera.mixin.client.backend;

import com.ephemera.core.render.GlVendor;
import com.ephemera.render.backend.DispatchSettings;
import com.ephemera.render.backend.GlEncoderBridge;
import com.ephemera.render.backend.GlFrameWait;
import com.ephemera.render.backend.GlRenderPassPool;
import com.ephemera.render.backend.GlSharedFence;
import com.ephemera.render.backend.GlStateCache;
import com.ephemera.render.backend.GlTextureMipState;
import com.ephemera.render.backend.GlUniformEntrySet;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.buffers.GpuFence;
import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.opengl.Uniform;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.ScissorState;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import net.minecraft.SharedConstants;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.system.Platform;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import static org.lwjgl.opengl.GL30C.GL_DRAW_FRAMEBUFFER;
import static org.lwjgl.opengl.GL31C.GL_UNIFORM_BUFFER;
import static org.lwjgl.opengl.GL32C.GL_SYNC_FLUSH_COMMANDS_BIT;
import static org.lwjgl.opengl.GL32C.GL_TIMEOUT_EXPIRED;
import static org.lwjgl.opengl.GL32C.GL_WAIT_FAILED;
import static org.lwjgl.opengl.GL40C.GL_DRAW_INDIRECT_BUFFER;

@Mixin(targets = "com.mojang.blaze3d.opengl.GlCommandEncoder")
abstract class GlCommandEncoderMixin implements GlEncoderBridge {
	@Shadow @Final private long[] fences;
	@Shadow private long currentSubmitIndex;
	@Unique private static final long EPHEMERA$ZERO_POLL_COALESCE_NS = 50_000L;
	@Unique private final long[] ephemera$zeroPollChecked = {-1L, -1L};
	@Unique private final long[] ephemera$zeroPollNs = {0L, 0L};
	@Unique private long ephemera$cachedFenceSubmitIndex = -1L;
	@Unique private GlSharedFence ephemera$cachedFence;
	@Unique private GlFrameWait ephemera$frameWait;
	@Unique private static long ephemera$mipGeneration;
	@Unique private static boolean ephemera$previouslyEnabled;
	@Unique private Object ephemera$drawBuffersPass;
	@Unique private int ephemera$drawFramebuffer;
	@Unique private Map<String, Uniform> ephemera$lastUniforms;
	@Unique private Set<Map.Entry<String, Uniform>> ephemera$textureUniforms;
	@Unique private GlUniformEntrySet<Map.Entry<String, Uniform>> ephemera$textureUniformArraySet;
	@Unique private boolean ephemera$setupDispatch;
	@Unique private Object ephemera$setupPass;
	@Unique private boolean ephemera$passOpen;
	@Unique private boolean ephemera$hadOpenPass;
	@Unique private ScissorState ephemera$lentDefaultScissor;

	@Inject(method = "<init>", at = @At("TAIL"))
	private void ephemera$resetDispatchCache(CallbackInfo ci) {
		if (Platform.get() == Platform.WINDOWS && GlVendor.isAmdOrAtiVendor(GL11C.glGetString(GL11C.GL_VENDOR))) {
			ephemera$frameWait = new GlFrameWait(GlStateManager::_glClientWaitSync, System::nanoTime);
		}
		GlStateCache.invalidateAll();
		GlRenderPassPool.clearTextureCache();
		ephemera$observeDispatch(DispatchSettings.refreshGlDispatch());
	}

	@Inject(method = "close", at = @At("HEAD"))
	private void ephemera$deletePendingFencesOnClose(CallbackInfo ci) {
		this.ephemera$cachedFence = null;
		this.ephemera$cachedFenceSubmitIndex = -1L;
		for (int i = 0; i < this.fences.length; i++) {
			long f = this.fences[i];
			if (f != 0L) {
				GL33C.glDeleteSync(f);
				this.fences[i] = 0L;
			}
		}
	}

	@Inject(method = "submit", at = @At("HEAD"))
	private void ephemera$checkDispatchAtSubmit(CallbackInfo ci) {
		ephemera$zeroPollChecked[0] = -1L;
		ephemera$zeroPollChecked[1] = -1L;
		ephemera$drawBuffersPass = null;
		ephemera$setupPass = null;
		// Reset per-frame so any raw GL calls made by third-party mods between frames never linger.
		GlStateCache.invalidateAll();
		ephemera$observeDispatch(DispatchSettings.refreshGlDispatch());
	}

	@Override
	public boolean ephemera$awaitSubmit(long submitIndex, long timeoutNs) {
		return awaitSubmit(submitIndex, timeoutNs);
	}

	/**
	 * @author Ephemera
	 * @reason Shares one {@link GlSharedFence} per {@code currentSubmitIndex} on the render thread
	 *         across all {@code StagedVertexBuffer$GpuBufferPool.endFrame()} and ring-buffer calls.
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

	@Inject(method = "trySetup", at = @At("HEAD"))
	private void ephemera$checkDispatch(@Coerce Object pass, Collection<String> dynamicUniforms,
			CallbackInfoReturnable<Boolean> ci) {
		boolean enabled = DispatchSettings.glDispatch();
		ephemera$setupDispatch = enabled;
		ephemera$setupPass = pass;
		ephemera$observeDispatch(enabled);
	}

	@Inject(method = "trySetup", at = @At("RETURN"))
	private void ephemera$clearSetupPass(CallbackInfoReturnable<Boolean> cir) {
		ephemera$setupPass = null;
		if (ephemera$textureUniformArraySet != null) {
			ephemera$textureUniformArraySet.resetReusable();
		}
	}

	/**
	 * Also reset and refresh live shader ownership per pass: mods that set raw GL state or
	 * activate an Iris shader pack between passes take effect before the first draw.
	 *
	 * <p>Vanilla's frontend {@code CommandEncoder} throws "Close the existing render pass before
	 * creating a new one!" while {@code isInRenderPass} is set, so passes on one encoder never
	 * overlap: by the time this backend method runs, the previous pass has run
	 * {@code submitRenderPass} and its lent default {@code ScissorState} is dead. A second frontend
	 * {@code CommandEncoder} sharing this backend instance (GlDevice caches it) sets
	 * {@code ephemera$hadOpenPass}, which forces the scissor redirect below to fall back to fresh
	 * allocations for the whole overlapping stretch.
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
	 * {@code GlRenderPass.defaultScissorState}, the remaining half of OpenGL's ScissorState churn —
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
		// Overlapping open passes (a second frontend CommandEncoder sharing this backend): hand out
		// a private instance and drop the stale lend so it is never lent to two live passes.
		ephemera$lentDefaultScissor = null;
		return new ScissorState();
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates per-poll {@code CallbackInfoReturnable} allocations (~12 MB / 5s) while
	 *         coalescing zero-timeout polls within 50 us.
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
		boolean coalesceZero = timeoutNs == 0L && DispatchSettings.glDispatch();
		long now = 0L;
		if (coalesceZero) {
			now = System.nanoTime();
			if (ephemera$zeroPollChecked[slot] == currentSubmitIndex
					&& now - ephemera$zeroPollNs[slot] < EPHEMERA$ZERO_POLL_COALESCE_NS) {
				return false;
			}
		}
		int status = timeoutNs == Long.MAX_VALUE && ephemera$frameWait != null
				&& GlFrameWait.eligible(currentSubmitIndex, submitIndex, timeoutNs, EphemeraPacerRuntime.allowGlFrameProbe())
			? ephemera$frameWait.await(fence)
			: GlStateManager._glClientWaitSync(fence, GL_SYNC_FLUSH_COMMANDS_BIT, timeoutNs);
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
	 * Invalidates cached GL state only when dispatch caching toggles. While disabled, nothing reads
	 * {@link GlStateCache} (every reader is gated on dispatch), so per-draw invalidation is wasted;
	 * invalidating on both transitions guarantees a clean cache whenever caching resumes.
	 */
	@Unique
	private void ephemera$observeDispatch(boolean enabled) {
		if (enabled != ephemera$previouslyEnabled) {
			if (!enabled) {
				ephemera$mipGeneration++;
			}
			ephemera$drawBuffersPass = null;
			GlStateCache.invalidateAll();
		}
		ephemera$previouslyEnabled = enabled;
	}

	@WrapOperation(method = "trySetup", at = @At(value = "INVOKE", ordinal = 1,
		target = "Ljava/util/Map;entrySet()Ljava/util/Set;"))
	private Set<Map.Entry<String, Uniform>> ephemera$skipCleanUniformBuffers(Map<String, Uniform> uniforms,
			Operation<Set<Map.Entry<String, Uniform>>> original, @Local(index = 5) boolean programChanged) {
		if (!ephemera$setupDispatch || SharedConstants.IS_RUNNING_IN_IDE || programChanged
				|| !(ephemera$setupPass instanceof DispatchSettings.GlUniformState state) || state.ephemera$hasDirtyUniforms()) {
			return original.call(uniforms);
		}
		if (ephemera$lastUniforms != uniforms) {
			// Clean UBO entries do no work. Sampler and texel-buffer entries replay texture state every draw.
			ArrayList<Map.Entry<String, Uniform>> textures = new ArrayList<>();
			for (Map.Entry<String, Uniform> entry : original.call(uniforms)) {
				if (!(entry.getValue() instanceof Uniform.Ubo)) {
					textures.add(entry);
				}
			}
			if (textures.isEmpty()) {
				ephemera$textureUniformArraySet = null;
				ephemera$textureUniforms = Set.of();
			} else {
				@SuppressWarnings("unchecked")
				Map.Entry<String, Uniform>[] arr = textures.toArray(new Map.Entry[0]);
				GlUniformEntrySet<Map.Entry<String, Uniform>> set = new GlUniformEntrySet<>(arr);
				ephemera$textureUniformArraySet = set;
				ephemera$textureUniforms = set;
			}
			ephemera$lastUniforms = uniforms;
		}
		return ephemera$textureUniforms;
	}

	@WrapOperation(method = "trySetup", at = @At(value = "INVOKE",
		target = "Lcom/mojang/blaze3d/opengl/GlStateManager;_texParameter(III)V"), require = 2)
	private void ephemera$setMipParameter(int target, int parameter, int level, Operation<Void> original,
			@Local(index = 24) GlTexture texture) {
		if (ephemera$setupDispatch && texture instanceof GlTextureMipState state) {
			long generation = ephemera$mipGeneration;
			if (!state.ephemera$hasMipParameter(parameter, level, generation)) {
				original.call(target, parameter, level);
				state.ephemera$recordMipParameter(parameter, level, generation);
			}
		} else {
			original.call(target, parameter, level);
		}
	}

	@WrapOperation(method = "trySetup", at = @At(value = "INVOKE",
		target = "Lorg/lwjgl/opengl/GL33C;glBindSampler(II)V"))
	private void ephemera$bindSampler(int unit, int sampler, Operation<Void> original) {
		if (ephemera$setupDispatch) {
			GlStateCache.bindSampler(unit, sampler);
		} else {
			original.call(unit, sampler);
		}
	}

	@WrapOperation(method = "trySetup", at = @At(value = "INVOKE",
		target = "Lorg/lwjgl/opengl/GL33C;glBindBufferRange(IIIJJ)V"))
	private void ephemera$bindSetupUniformBuffer(int target, int binding, int handle, long offset, long length,
			Operation<Void> original) {
		ephemera$bindUniformBufferRange(target, binding, handle, offset, length, original, ephemera$setupDispatch);
	}

	@WrapOperation(method = "lambda$executeDrawMultiple$0", at = @At(value = "INVOKE",
		target = "Lorg/lwjgl/opengl/GL33C;glBindBufferRange(IIIJJ)V"))
	private static void ephemera$bindBatchUniformBuffer(int target, int binding, int handle, long offset, long length,
			Operation<Void> original) {
		ephemera$bindUniformBufferRange(target, binding, handle, offset, length, original, DispatchSettings.glDispatch());
	}

	@Unique
	private static void ephemera$bindUniformBufferRange(int target, int binding, int handle, long offset, long length,
			Operation<Void> original, boolean enabled) {
		if (target == GL_UNIFORM_BUFFER) {
			if (enabled) {
				GlStateCache.bindUniformBufferRange(binding, handle, offset, length);
				return;
			}
			GlStateCache.invalidateUniformBinding(binding);
		}
		original.call(target, binding, handle, offset, length);
	}

	@WrapOperation(method = "executeDrawIndirect", at = @At(value = "INVOKE",
		target = "Lcom/mojang/blaze3d/opengl/GlStateManager;_glBindBuffer(II)V"), require = 2)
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

	// The HUD alternates pipelines per draw and vanilla re-binds the element array on every
	// indexed draw with a raw uncached glBindBuffer. The binding is VAO-scoped state and all VAO
	// binds are tracked, so skip when the same element buffer is already bound on this VAO.
	@WrapOperation(method = {"executeDraws", "drawFromBuffers"}, at = @At(value = "INVOKE",
		target = "Lcom/mojang/blaze3d/opengl/GlStateManager;_glBindBuffer(II)V"))
	private void ephemera$skipRedundantElementArrayBind(int target, int handle, Operation<Void> original) {
		if (target == GL30C.GL_ELEMENT_ARRAY_BUFFER && DispatchSettings.glDispatch()
			&& GlStateCache.isElementArrayBufferBound(handle)) {
			return;
		}
		original.call(target, handle);
	}

	@Inject(method = "trySetup", at = @At(value = "INVOKE",
		target = "Ljava/util/Set;clear()V", shift = At.Shift.AFTER), cancellable = true)
	private void ephemera$setDrawBuffers(@Coerce Object pass, Collection<String> dynamicUniforms,
			CallbackInfoReturnable<Boolean> cir) {
		if (!ephemera$setupDispatch || !(pass instanceof GlStateCache.RenderPassState state)) {
			return;
		}
		int[] buffers = GlStateCache.drawBuffers(state.ephemera$colorAttachmentCount());
		if (buffers == null) {
			return;
		}
		int framebuffer = GlStateManager.getFrameBuffer(GL_DRAW_FRAMEBUFFER);
		if (pass != ephemera$drawBuffersPass || framebuffer != ephemera$drawFramebuffer) {
			GL33C.glDrawBuffers(buffers);
			ephemera$drawBuffersPass = pass;
			ephemera$drawFramebuffer = framebuffer;
		}
		state.ephemera$applyScissor();
		cir.setReturnValue(true);
	}

	@Inject(method = "submitRenderPass", at = @At("HEAD"))
	private void ephemera$onSubmitRenderPass(CallbackInfo ci) {
		ephemera$drawBuffersPass = null;
		ephemera$setupPass = null;
		ephemera$passOpen = false;
	}

	@Inject(method = "clearDepthTexture", at = @At("HEAD"))
	private void ephemera$invalidateDrawBuffers(CallbackInfo ci) {
		ephemera$drawBuffersPass = null;
	}
}
