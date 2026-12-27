package com.ephemera.mixin.client.backend;

import com.ephemera.core.render.GlVendor;
import com.ephemera.core.render.SubmitDepth;
import com.ephemera.platform.RenderPlatform;
import com.ephemera.render.backend.DispatchSettings;
import com.ephemera.render.backend.GlDxgiAsyncPresenter;
import com.ephemera.render.backend.GlEncoderBridge;
import com.ephemera.render.backend.GlFrameWait;
import com.ephemera.render.backend.GlRenderPassBridge;
import com.ephemera.render.backend.GlRenderPassPool;
import com.ephemera.render.backend.GlSharedFence;
import com.ephemera.render.backend.GlStateCache;
import com.ephemera.render.backend.GlTextureMipState;
import com.ephemera.render.backend.GlProgramBindings;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.ephemera.visuals.VisualsRuntime;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.buffers.GpuFence;
import com.mojang.blaze3d.opengl.GlCommandEncoder;
import com.mojang.blaze3d.opengl.GlDevice;
import com.mojang.blaze3d.opengl.GlProgram;
import com.mojang.blaze3d.opengl.GlRenderPass;
import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.opengl.GlTransientMemory;
import com.mojang.blaze3d.opengl.Uniform;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderPassDescriptor;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.ScissorState;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.joml.Vector4fc;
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
abstract class GlCommandEncoderMixin implements GlEncoderBridge, GlRenderPassBridge.EncoderPool {
	@Shadow @Final private long[] fences;
	@Shadow @Final private GlTransientMemory transientMemory;
	@Shadow private long currentSubmitIndex;
	@Shadow private RenderPipeline lastPipeline;
	@Shadow public abstract void clearColorTexture(GpuTexture texture, Vector4fc color);
	@Shadow public abstract void clearDepthTexture(GpuTexture texture, double depth);
	@Shadow public abstract void clearColorAndDepthTextures(GpuTexture colorTex, Vector4fc color, GpuTexture depthTex, double depth);
	@Unique private static final boolean EPHEMERA$DIAG_GL = Boolean.getBoolean("ephemera.diag.gl");
	@Unique private static final boolean EPHEMERA$DEFER_RETIREMENT = !"false".equals(System.getProperty("ephemera.gl.deferWait"));
	@Unique private static final boolean EPHEMERA$PASS_CONTINUITY = !"false".equals(System.getProperty("ephemera.gl.passContinuity"));
	@Unique private static final boolean EPHEMERA$COALESCE_CLEARS = !"false".equals(System.getProperty("ephemera.gl.coalesceClears"));
	@Unique private static final boolean EPHEMERA$CLEAN_SETUP = !"false".equals(System.getProperty("ephemera.gl.cleanSetup"));
	@Unique private static final long EPHEMERA$ZERO_POLL_COALESCE_NS = 50_000L;
	@Unique private boolean ephemera$deferredFboUnbind;
	@Unique private int ephemera$deferredFboId;
	@Unique private GpuTexture ephemera$pendingClearColorTex;
	@Unique private float ephemera$pendingClearR;
	@Unique private float ephemera$pendingClearG;
	@Unique private float ephemera$pendingClearB;
	@Unique private float ephemera$pendingClearA;
	@Unique private GpuTexture ephemera$pendingClearDepthTex;
	@Unique private double ephemera$pendingClearDepth;
	@Unique private boolean ephemera$flushingClears;
	@Unique private boolean ephemera$foldClearColor;
	@Unique private float ephemera$foldClearR;
	@Unique private float ephemera$foldClearG;
	@Unique private float ephemera$foldClearB;
	@Unique private float ephemera$foldClearA;
	@Unique private boolean ephemera$foldClearDepth;
	@Unique private double ephemera$foldClearDepthVal;
	@Unique private Object ephemera$cleanPass;
	@Unique private Object ephemera$cleanPipeline;
	@Unique private int ephemera$cleanRevision = -1;
	@Unique private int ephemera$cleanFramebuffer = -1;
	@Unique private int ephemera$cleanBatchUboEpoch = -1;
	@Unique private static int ephemera$batchUboEpoch;
	@Unique private boolean ephemera$deferRetirementArmed;
	@Unique private boolean ephemera$hasDeferredRetirement;
	@Unique private long ephemera$deferredWaitIndex;
	@Unique private boolean ephemera$retiringFrame;
	@Unique private long ephemera$externallyCompletedSubmit = -1L;
	@Unique private int[] ephemera$glTsQueries;
	@Unique private final long[] ephemera$glTsSubmit = {-1L, -1L, -1L, -1L};
	@Unique private final boolean[] ephemera$glTsEnd = new boolean[4];
	@Unique private boolean ephemera$glTsStartWritten;
	@Unique private long ephemera$glLastEndNs;
	@Unique private long ephemera$glLastRetired = Long.MIN_VALUE;
	@Unique private long ephemera$glDiagLastReportNs;
	@Unique private long ephemera$glDiagFrames;
	@Unique private long ephemera$glDiagWaitNs;
	@Unique private long ephemera$glDiagSwapNs;
	@Unique private long ephemera$glDiagGpuNs;
	@Unique private long ephemera$glDiagIdleNs;
	@Unique private long ephemera$glDiagIdleHits;
	@Unique private long ephemera$glDiagSamples;
	@Unique private long ephemera$glSubmitStartNs;
	// One entry per fence slot; GlSubmitDepthMixin can grow the ring up to SubmitDepth.MAX.
	@Unique private final long[] ephemera$zeroPollChecked = new long[SubmitDepth.MAX];
	@Unique private final long[] ephemera$zeroPollNs = new long[SubmitDepth.MAX];
	@Unique private long ephemera$cachedFenceSubmitIndex = -1L;
	@Unique private GlSharedFence ephemera$cachedFence;
	@Unique private GlFrameWait ephemera$frameWait;
	@Unique private static long ephemera$mipGeneration;
	@Unique private static boolean ephemera$previouslyEnabled;
	@Unique private Object ephemera$drawBuffersPass;
	@Unique private int ephemera$drawFramebuffer;
	@Shadow private GlProgram lastProgram;
	@Unique private GlProgramBindings ephemera$bindings;
	@Unique private boolean ephemera$setupDispatch;
	@Unique private Object ephemera$setupPass;
	@Unique private boolean ephemera$passOpen;
	@Unique private boolean ephemera$hadOpenPass;
	@Unique private ScissorState ephemera$lentDefaultScissor;
	/** One closed pass parked with its pooled storage, reinitialized by the next non-overlapping pass. */
	@Unique private GlRenderPass ephemera$pooledRenderPass;

	@Inject(method = "<init>", at = @At("TAIL"))
	private void ephemera$resetDispatchCache(CallbackInfo ci) {
		Arrays.fill(ephemera$zeroPollChecked, -1L);
		if (Platform.get() == Platform.WINDOWS && GlVendor.isAmdOrAtiVendor(GL11C.glGetString(GL11C.GL_VENDOR))) {
			ephemera$frameWait = new GlFrameWait(GlStateManager::_glClientWaitSync, System::nanoTime);
		}
		if (EPHEMERA$DIAG_GL) {
			ephemera$glTsQueries = new int[8];
			org.lwjgl.opengl.GL15C.glGenQueries(ephemera$glTsQueries);
		}
		GlStateCache.invalidateAll();
		GlRenderPassPool.clearTextureCache();
		ephemera$observeDispatch(DispatchSettings.refreshGlDispatch());
	}

	@Inject(method = "close", at = @At("HEAD"))
	private void ephemera$deletePendingFencesOnClose(CallbackInfo ci) {
		if (ephemera$frameWait != null && (EPHEMERA$DIAG_GL || System.getProperty("ephemera.bench.runId") != null)) {
			org.slf4j.LoggerFactory.getLogger("Ephemera/GlDiag").info("Native swap backoffs={}, early retirement frames={}",
				ephemera$frameWait.backoffs(), ephemera$frameWait.earlyFrames());
		}
		ephemera$deferRetirementArmed = false;
		ephemera$hasDeferredRetirement = false;
		ephemera$externallyCompletedSubmit = -1L;
		ephemera$pendingClearColorTex = null;
		ephemera$pendingClearDepthTex = null;
		ephemera$deferredFboUnbind = false;
		ephemera$cleanPass = null;
		ephemera$cleanPipeline = null;
		GlRenderPass parked = this.ephemera$pooledRenderPass;
		if (parked != null) {
			this.ephemera$pooledRenderPass = null;
			if ((Object) parked instanceof GlRenderPassPool.Releasable releasable) {
				releasable.ephemera$releasePassStorage();
			}
		}
		this.ephemera$cachedFence = null;
		this.ephemera$cachedFenceSubmitIndex = -1L;
		if (this.ephemera$glTsQueries != null) {
			org.lwjgl.opengl.GL15C.glDeleteQueries(this.ephemera$glTsQueries);
			this.ephemera$glTsQueries = null;
		}
		for (int i = 0; i < this.fences.length; i++) {
			long f = this.fences[i];
			if (f != 0L) {
				GL33C.glDeleteSync(f);
				this.fences[i] = 0L;
			}
		}
	}

	@Override
	public GlFrameWait ephemera$nativeFrameWait() {
		return ephemera$frameWait;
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
		long t0 = EPHEMERA$DIAG_GL ? System.nanoTime() : 0L;
		ephemera$retiringFrame = true;
		try {
			if (!awaitSubmit(waitIdx, Long.MAX_VALUE)) {
				throw new IllegalStateException("Failed to wait for frame completion");
			}
		} finally {
			ephemera$retiringFrame = false;
		}
		transientMemory.rotate();
		if (EPHEMERA$DIAG_GL) {
			ephemera$recordGlDiagSample(System.nanoTime() - t0, waitIdx);
		}
	}

	@Unique
	private void ephemera$flushDeferredFboUnbind() {
		if (ephemera$deferredFboUnbind) {
			ephemera$deferredFboUnbind = false;
			GlStateManager._glBindFramebuffer(36160, 0);
		}
	}

	@Unique
	private static boolean ephemera$canDeferFullClear(GpuTexture texture) {
		return EPHEMERA$COALESCE_CLEARS
			&& DispatchSettings.glDispatch()
			&& texture != null
			&& !texture.isClosed()
			&& texture.getMipLevels() == 1
			&& texture.getDepthOrLayers() == 1;
	}

	@Unique
	private static boolean ephemera$isFullTextureArea(GpuTextureView view, RenderPass.RenderArea area) {
		if (view == null || area == null || view.baseMipLevel() != 0 || view.mipLevels() != 1) {
			return false;
		}
		GpuTexture tex = view.texture();
		return area.x() == 0 && area.y() == 0
			&& area.width() == tex.getWidth(0) && area.height() == tex.getHeight(0);
	}

	@Unique
	private void ephemera$flushPendingClears() {
		GpuTexture colorTex = ephemera$pendingClearColorTex;
		GpuTexture depthTex = ephemera$pendingClearDepthTex;
		if (colorTex == null && depthTex == null) {
			return;
		}
		ephemera$pendingClearColorTex = null;
		ephemera$pendingClearDepthTex = null;
		ephemera$deferredFboUnbind = false;
		ephemera$cleanPass = null;
		ephemera$cleanPipeline = null;
		ephemera$drawBuffersPass = null;
		ephemera$flushingClears = true;
		try {
			boolean cLive = colorTex != null && !colorTex.isClosed();
			boolean dLive = depthTex != null && !depthTex.isClosed();
			if (cLive && dLive
				&& colorTex.getWidth(0) == depthTex.getWidth(0)
				&& colorTex.getHeight(0) == depthTex.getHeight(0)) {
				clearColorAndDepthTextures(colorTex,
					new org.joml.Vector4f(ephemera$pendingClearR, ephemera$pendingClearG, ephemera$pendingClearB, ephemera$pendingClearA),
					depthTex, ephemera$pendingClearDepth);
			} else {
				if (cLive) {
					clearColorTexture(colorTex,
						new org.joml.Vector4f(ephemera$pendingClearR, ephemera$pendingClearG, ephemera$pendingClearB, ephemera$pendingClearA));
				}
				if (dLive) {
					clearDepthTexture(depthTex, ephemera$pendingClearDepth);
				}
			}
		} finally {
			ephemera$flushingClears = false;
		}
	}

	@WrapMethod(method = "clearColorTexture")
	private void ephemera$deferFullColorClear(GpuTexture texture, Vector4fc color, Operation<Void> original) {
		if (ephemera$hasDeferredRetirement) {
			ephemera$drainDeferredRetirement();
		}
		if (!ephemera$flushingClears && !ephemera$passOpen && color != null && ephemera$canDeferFullClear(texture)) {
			if (ephemera$pendingClearColorTex != null && ephemera$pendingClearColorTex != texture) {
				ephemera$flushPendingClears();
			}
			ephemera$pendingClearColorTex = texture;
			ephemera$pendingClearR = color.x();
			ephemera$pendingClearG = color.y();
			ephemera$pendingClearB = color.z();
			ephemera$pendingClearA = color.w();
			return;
		}
		if (!ephemera$flushingClears) {
			ephemera$flushPendingClears();
		}
		ephemera$deferredFboUnbind = false;
		ephemera$cleanPass = null;
		ephemera$cleanPipeline = null;
		original.call(texture, color);
	}

	@WrapMethod(method = "clearDepthTexture")
	private void ephemera$deferFullDepthClear(GpuTexture texture, double depth, Operation<Void> original) {
		if (ephemera$hasDeferredRetirement) {
			ephemera$drainDeferredRetirement();
		}
		ephemera$drawBuffersPass = null;
		if (!ephemera$flushingClears && !ephemera$passOpen && ephemera$canDeferFullClear(texture)) {
			if (ephemera$pendingClearDepthTex != null && ephemera$pendingClearDepthTex != texture) {
				ephemera$flushPendingClears();
			}
			ephemera$pendingClearDepthTex = texture;
			ephemera$pendingClearDepth = depth;
			return;
		}
		if (!ephemera$flushingClears) {
			ephemera$flushPendingClears();
		}
		ephemera$deferredFboUnbind = false;
		ephemera$cleanPass = null;
		ephemera$cleanPipeline = null;
		original.call(texture, depth);
	}

	@WrapMethod(method = "clearColorAndDepthTextures(Lcom/mojang/blaze3d/textures/GpuTexture;Lorg/joml/Vector4fc;Lcom/mojang/blaze3d/textures/GpuTexture;D)V")
	private void ephemera$deferFullColorAndDepthClear(GpuTexture colorTex, Vector4fc color, GpuTexture depthTex, double depth,
													  Operation<Void> original) {
		if (ephemera$hasDeferredRetirement) {
			ephemera$drainDeferredRetirement();
		}
		if (!ephemera$flushingClears && !ephemera$passOpen && color != null
			&& ephemera$canDeferFullClear(colorTex) && ephemera$canDeferFullClear(depthTex)) {
			if ((ephemera$pendingClearColorTex != null && ephemera$pendingClearColorTex != colorTex)
				|| (ephemera$pendingClearDepthTex != null && ephemera$pendingClearDepthTex != depthTex)) {
				ephemera$flushPendingClears();
			}
			ephemera$pendingClearColorTex = colorTex;
			ephemera$pendingClearR = color.x();
			ephemera$pendingClearG = color.y();
			ephemera$pendingClearB = color.z();
			ephemera$pendingClearA = color.w();
			ephemera$pendingClearDepthTex = depthTex;
			ephemera$pendingClearDepth = depth;
			return;
		}
		if (!ephemera$flushingClears) {
			ephemera$flushPendingClears();
		}
		ephemera$deferredFboUnbind = false;
		ephemera$cleanPass = null;
		ephemera$cleanPipeline = null;
		original.call(colorTex, color, depthTex, depth);
	}

	@Inject(method = "submit", at = @At("HEAD"))
	private void ephemera$checkDispatchAtSubmit(CallbackInfo ci) {
		// Retire any prior deferred frame before starting another submit while preserving a fresh arm.
		ephemera$finishPendingRetirement();
		ephemera$flushPendingClears();
		ephemera$flushDeferredFboUnbind();
		if (EPHEMERA$DIAG_GL) {
			ephemera$glSubmitStartNs = System.nanoTime();
			if (ephemera$glTsStartWritten && ephemera$glTsQueries != null) {
				int slot = (int) (currentSubmitIndex & 3L);
				GL33C.glQueryCounter(ephemera$glTsQueries[slot * 2 + 1], GL33C.GL_TIMESTAMP);
				ephemera$glTsEnd[slot] = true;
				ephemera$glTsStartWritten = false;
			}
		}
		Arrays.fill(ephemera$zeroPollChecked, -1L);
		ephemera$drawBuffersPass = null;
		ephemera$setupPass = null;
		ephemera$cleanPass = null;
		ephemera$cleanPipeline = null;
		// Reset per-frame so any raw GL calls made by third-party mods between frames never linger.
		GlStateCache.invalidateAll();
		ephemera$observeDispatch(DispatchSettings.refreshGlDispatch());
	}

	@WrapOperation(
		method = "submit",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/opengl/GlCommandEncoder;awaitSubmit(JJ)Z")
	)
	private boolean ephemera$deferMandatoryWaitInSubmit(GlCommandEncoder self, long submitIndex, long timeoutNs,
														Operation<Boolean> original) {
		if (ephemera$deferRetirementArmed && timeoutNs == Long.MAX_VALUE) {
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
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/opengl/GlTransientMemory;rotate()V")
	)
	private void ephemera$deferRotateWithWait(GlTransientMemory memory, Operation<Void> original) {
		if (ephemera$hasDeferredRetirement) {
			return;
		}
		original.call(memory);
	}

	@Inject(method = "transientMemory", at = @At("HEAD"))
	private void ephemera$drainBeforeTransientMemory(CallbackInfoReturnable<?> cir) {
		if (ephemera$hasDeferredRetirement) {
			ephemera$drainDeferredRetirement();
		}
	}

	@Inject(
		method = {
			"writeToBuffer", "copyToBuffer"
		},
		at = @At("HEAD")
	)
	private void ephemera$drainBeforeBufferUse(CallbackInfo ci) {
		if (ephemera$hasDeferredRetirement) {
			ephemera$drainDeferredRetirement();
		}
	}

	@Override
	public void ephemera$flushBeforeExternalPresent() {
		if (ephemera$hasDeferredRetirement) {
			ephemera$drainDeferredRetirement();
		}
		ephemera$flushPendingClears();
		ephemera$flushDeferredFboUnbind();
		ephemera$cleanPass = null;
		ephemera$cleanPipeline = null;
	}

	@Inject(
		method = {
			"writeToTexture", "copyBufferToTexture", "copyTextureToBuffer", "copyTextureToTexture",
			"clearColorAndDepthTextures(Lcom/mojang/blaze3d/textures/GpuTexture;Lorg/joml/Vector4fc;Lcom/mojang/blaze3d/textures/GpuTexture;DIIII)V",
			"presentTexture", "writeTimestamp"
		},
		at = @At("HEAD")
	)
	private void ephemera$drainAndFlushBeforeTextureOrPresentUse(CallbackInfo ci) {
		ephemera$flushBeforeExternalPresent();
	}

	@Inject(method = "submit", at = @At("RETURN"))
	private void ephemera$diagGlSubmitReturn(CallbackInfo ci) {
		if (!EPHEMERA$DIAG_GL || ephemera$hasDeferredRetirement) return;
		ephemera$recordGlDiagSample(System.nanoTime() - ephemera$glSubmitStartNs, currentSubmitIndex - fences.length);
	}

	@Override
	public void ephemera$recordDiagSwap(long swapNs) {
		if (EPHEMERA$DIAG_GL) {
			ephemera$glDiagSwapNs += swapNs;
		}
	}

	@Unique
	private void ephemera$recordGlDiagSample(long waitNs, long retired) {
		long now = System.nanoTime();
		ephemera$glDiagWaitNs += waitNs;
		ephemera$glDiagFrames++;
		if (retired > 0L && ephemera$glTsQueries != null) {
			int slot = (int) (retired & 3L);
			if (ephemera$glTsEnd[slot] && ephemera$glTsSubmit[slot] == retired) {
				ephemera$glTsEnd[slot] = false;
				int avail = org.lwjgl.opengl.GL15C.glGetQueryObjecti(ephemera$glTsQueries[slot * 2 + 1], org.lwjgl.opengl.GL15C.GL_QUERY_RESULT_AVAILABLE);
				if (avail != 0) {
					long t0 = GL33C.glGetQueryObjecti64(ephemera$glTsQueries[slot * 2], org.lwjgl.opengl.GL15C.GL_QUERY_RESULT);
					long t1 = GL33C.glGetQueryObjecti64(ephemera$glTsQueries[slot * 2 + 1], org.lwjgl.opengl.GL15C.GL_QUERY_RESULT);
					if (t1 > t0) {
						long idle = 0L;
						long start = t0;
						if (ephemera$glLastRetired == retired - 1L) {
							if (t0 > ephemera$glLastEndNs) idle = t0 - ephemera$glLastEndNs;
							else if (ephemera$glLastEndNs > t0) start = ephemera$glLastEndNs;
						}
						ephemera$glLastEndNs = t1;
						ephemera$glLastRetired = retired;
						if (t1 > start) {
							ephemera$glDiagGpuNs += (t1 - start);
							ephemera$glDiagIdleNs += idle;
							if (idle > 15_000L) ephemera$glDiagIdleHits++;
							ephemera$glDiagSamples++;
						}
					}
				}
			}
		}
		if (ephemera$glDiagLastReportNs == 0L) {
			ephemera$glDiagLastReportNs = now;
		} else if (now - ephemera$glDiagLastReportNs >= 2_000_000_000L && ephemera$glDiagFrames > 0L) {
			long elapsed = now - ephemera$glDiagLastReportNs;
			long s = Math.max(1L, ephemera$glDiagSamples);
			double frameUs = (elapsed / 1000.0) / ephemera$glDiagFrames;
			double swapUs = ephemera$glDiagSwapNs / (ephemera$glDiagFrames * 1000.0);
			double waitUs = ephemera$glDiagWaitNs / (ephemera$glDiagFrames * 1000.0);
			double renderUs = Math.max(0.0, frameUs - swapUs - waitUs);
			org.slf4j.LoggerFactory.getLogger("Ephemera/GlDiag").info(
				"GlDiag: fps={} frame={}us | render={}us swap={}us submitWait={}us | gpu={}us idle={}us ({}% >15us, n={})",
				String.format("%.1f", ephemera$glDiagFrames * 1e9 / elapsed),
				String.format("%.0f", frameUs),
				String.format("%.0f", renderUs),
				String.format("%.0f", swapUs),
				String.format("%.0f", waitUs),
				String.format("%.0f", ephemera$glDiagGpuNs / (s * 1000.0)),
				String.format("%.1f", ephemera$glDiagIdleNs / (s * 1000.0)),
				String.format("%.1f", 100.0 * ephemera$glDiagIdleHits / s),
				ephemera$glDiagSamples
			);
			ephemera$glDiagFrames = 0L;
			ephemera$glDiagWaitNs = 0L;
			ephemera$glDiagSwapNs = 0L;
			ephemera$glDiagGpuNs = 0L;
			ephemera$glDiagIdleNs = 0L;
			ephemera$glDiagIdleHits = 0L;
			ephemera$glDiagSamples = 0L;
			ephemera$glDiagLastReportNs = now;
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

	@Override
	public boolean ephemera$awaitSubmit(long submitIndex, long timeoutNs) {
		return awaitSubmit(submitIndex, timeoutNs);
	}

	@Override
	public boolean ephemera$parkRenderPass(GlRenderPass pass) {
		if (this.ephemera$pooledRenderPass != null || this.ephemera$hadOpenPass
			|| !DispatchSettings.glDispatch() || !RenderSystem.isOnRenderThread()) {
			return false;
		}
		this.ephemera$pooledRenderPass = pass;
		return true;
	}

	/**
	 * Reuses the parked pass instead of allocating a {@code GlRenderPass}. Passes on one encoder
	 * never overlap ({@code ephemera$hadOpenPass} covers a second frontend sharing this backend),
	 * so the parked pass has finished closing before it is handed out again.
	 */
	@Redirect(method = "createRenderPass",
		at = @At(value = "NEW", target = "com/mojang/blaze3d/opengl/GlRenderPass"))
	private GlRenderPass ephemera$reusePooledGlRenderPass(
		GlCommandEncoder enc,
		GlDevice dev,
		boolean hasDepthTexture,
		int colorAttachmentCount,
		ScissorState defaultScissorState
	) {
		GlRenderPass pooled = this.ephemera$pooledRenderPass;
		if (pooled != null && !this.ephemera$hadOpenPass
			&& DispatchSettings.glDispatch() && RenderSystem.isOnRenderThread()) {
			this.ephemera$pooledRenderPass = null;
			if ((Object) pooled instanceof GlRenderPassBridge bridge
				&& bridge.ephemera$tryReinit(enc, dev, hasDepthTexture, colorAttachmentCount, defaultScissorState)) {
				return pooled;
			}
			if ((Object) pooled instanceof GlRenderPassPool.Releasable releasable) {
				releasable.ephemera$releasePassStorage();
			}
		}
		return new GlRenderPass(enc, dev, hasDepthTexture, colorAttachmentCount, defaultScissorState);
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

	@WrapMethod(method = "trySetup")
	private boolean ephemera$fastCleanSetup(@Coerce Object pass, Collection<String> dynamicUniforms, Operation<Boolean> original) {
		if (EPHEMERA$CLEAN_SETUP
			&& !GlRenderPass.VALIDATION
			&& !SharedConstants.IS_RUNNING_IN_IDE
			&& pass == ephemera$cleanPass
			&& DispatchSettings.glDispatch()
			&& ephemera$cleanRevision == GlStateCache.stateRevision()
			&& ephemera$cleanBatchUboEpoch == ephemera$batchUboEpoch
			&& ephemera$cleanFramebuffer == GlStateManager.getFrameBuffer(GL_DRAW_FRAMEBUFFER)
			&& pass instanceof GlStateCache.RenderPassState state
			&& state.ephemera$isCleanForSetup(ephemera$cleanPipeline)) {
			return true;
		}
		boolean ok = original.call(pass, dynamicUniforms);
		if (ok && ephemera$setupDispatch && !GlRenderPass.VALIDATION && !SharedConstants.IS_RUNNING_IN_IDE
			&& pass instanceof GlStateCache.RenderPassState state) {
			state.ephemera$markScissorClean();
			ephemera$cleanPass = pass;
			ephemera$cleanPipeline = state.ephemera$currentPipeline();
			ephemera$cleanRevision = GlStateCache.stateRevision();
			ephemera$cleanFramebuffer = GlStateManager.getFrameBuffer(GL_DRAW_FRAMEBUFFER);
			ephemera$cleanBatchUboEpoch = ephemera$batchUboEpoch;
		} else {
			ephemera$cleanPass = null;
			ephemera$cleanPipeline = null;
		}
		return ok;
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
		if (ephemera$bindings != null) {
			ephemera$bindings.all.resetReusable();
			ephemera$bindings.textures.resetReusable();
			ephemera$bindings = null;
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
	private void ephemera$invalidateCacheAtPass(RenderPassDescriptor descriptor, CallbackInfoReturnable<?> cir) {
		if (ephemera$hasDeferredRetirement) {
			ephemera$drainDeferredRetirement();
		}
		if (EPHEMERA$DIAG_GL && !ephemera$glTsStartWritten && ephemera$glTsQueries != null) {
			int slot = (int) (currentSubmitIndex & 3L);
			GL33C.glQueryCounter(ephemera$glTsQueries[slot * 2], GL33C.GL_TIMESTAMP);
			ephemera$glTsSubmit[slot] = currentSubmitIndex;
			ephemera$glTsEnd[slot] = false;
			ephemera$glTsStartWritten = true;
		}
		ephemera$foldClearColor = false;
		ephemera$foldClearDepth = false;
		if (ephemera$pendingClearColorTex != null || ephemera$pendingClearDepthTex != null) {
			List<RenderPassDescriptor.Attachment<java.util.Optional<Vector4fc>>> colors = descriptor.colorAttachments();
			boolean singleColor = colors != null && colors.size() == 1
				&& colors.get(0) != null && colors.get(0).textureView() != null;
			GpuTextureView cView = singleColor ? colors.get(0).textureView() : null;
			boolean cHasClear = singleColor && colors.get(0).clearValue().isPresent();
			RenderPassDescriptor.Attachment<java.util.OptionalDouble> dAtt = descriptor.depthAttachment();
			GpuTextureView dView = dAtt != null ? dAtt.textureView() : null;
			boolean dHasClear = dAtt != null && dAtt.clearValue().isPresent();
			RenderPass.RenderArea area = RenderPlatform.renderArea(descriptor);

			if (ephemera$pendingClearColorTex != null && singleColor
				&& cView.texture() == ephemera$pendingClearColorTex
				&& ephemera$isFullTextureArea(cView, area)) {
				ephemera$pendingClearColorTex = null;
				if (!cHasClear) {
					ephemera$foldClearColor = true;
					ephemera$foldClearR = ephemera$pendingClearR;
					ephemera$foldClearG = ephemera$pendingClearG;
					ephemera$foldClearB = ephemera$pendingClearB;
					ephemera$foldClearA = ephemera$pendingClearA;
				}
			}
			if (ephemera$pendingClearDepthTex != null && dView != null
				&& dView.texture() == ephemera$pendingClearDepthTex
				&& ephemera$isFullTextureArea(dView, area)) {
				ephemera$pendingClearDepthTex = null;
				if (!dHasClear) {
					ephemera$foldClearDepth = true;
					ephemera$foldClearDepthVal = ephemera$pendingClearDepth;
				}
			}
			if (ephemera$pendingClearColorTex != null || ephemera$pendingClearDepthTex != null) {
				ephemera$flushPendingClears();
			}
		}
		boolean dispatch = DispatchSettings.refreshGlDispatch();
		boolean continuous = ephemera$deferredFboUnbind && EPHEMERA$PASS_CONTINUITY && dispatch
			&& !ephemera$passOpen && !VisualsRuntime.externalShadersActive()
			&& GlStateManager.getFrameBuffer(GL_DRAW_FRAMEBUFFER) == ephemera$deferredFboId;
		ephemera$deferredFboUnbind = false;
		ephemera$hadOpenPass = ephemera$passOpen;
		ephemera$passOpen = true;
		ephemera$cleanPass = null;
		ephemera$cleanPipeline = null;
		if (!continuous) {
			GlStateCache.invalidateAll();
		}
		ephemera$observeDispatch(dispatch);
	}

	@Inject(method = "createRenderPass", at = @At("RETURN"))
	private void ephemera$applyFoldedClearsAfterPassBind(RenderPassDescriptor descriptor, CallbackInfoReturnable<?> cir) {
		if (!ephemera$foldClearColor && !ephemera$foldClearDepth) {
			return;
		}
		boolean doColor = ephemera$foldClearColor;
		boolean doDepth = ephemera$foldClearDepth;
		ephemera$foldClearColor = false;
		ephemera$foldClearDepth = false;
		int mask = 0;
		GlStateManager._disableScissorTest();
		if (doColor) {
			GL33C.glClearColor(ephemera$foldClearR, ephemera$foldClearG, ephemera$foldClearB, ephemera$foldClearA);
			GlStateManager._colorMask(15);
			mask |= GL11C.GL_COLOR_BUFFER_BIT;
		}
		if (doDepth) {
			GL33C.glClearDepth(ephemera$foldClearDepthVal);
			GlStateManager._depthMask(true);
			mask |= GL11C.GL_DEPTH_BUFFER_BIT;
		}
		if (mask != 0) {
			GlStateManager._clear(mask);
			this.lastPipeline = null;
		}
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
		long waitStart = timeoutNs != 0L && FrameStallDiagnostics.isEnabled() ? System.nanoTime() : 0L;
		boolean probe = timeoutNs == Long.MAX_VALUE && ephemera$frameWait != null
			&& GlFrameWait.eligible(currentSubmitIndex, submitIndex, timeoutNs, EphemeraPacerRuntime.allowGlFrameProbe());
		boolean dxgiProbe = probe && ephemera$retiringFrame && GlDxgiAsyncPresenter.ownsCurrentFrame();
		int status;
		if (dxgiProbe) status = ephemera$frameWait.awaitDxgi(fence, waitStart);
		else if (probe) status = ephemera$frameWait.await(fence);
		else status = GlStateManager._glClientWaitSync(fence, GL_SYNC_FLUSH_COMMANDS_BIT, timeoutNs);
		if (waitStart != 0L) {
			long elapsed = System.nanoTime() - waitStart;
			FrameStallDiagnostics.addFenceWaitNs(elapsed);
			if (elapsed >= 2_000_000L) {
				FrameStallDiagnostics.recordGlWait(elapsed, currentSubmitIndex - submitIndex,
					ephemera$retiringFrame, GlDxgiAsyncPresenter.ownsCurrentFrame(),
					dxgiProbe ? ephemera$frameWait.probeBeforeBlockNs() : -1L);
			}
		}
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
				ephemera$flushPendingClears();
				ephemera$flushDeferredFboUnbind();
			}
			ephemera$drawBuffersPass = null;
			ephemera$cleanPass = null;
			ephemera$cleanPipeline = null;
			GlStateCache.invalidateAll();
		}
		ephemera$previouslyEnabled = enabled;
	}

	@Redirect(method = "trySetup", at = @At(value = "INVOKE", ordinal = 1,
		target = "Ljava/util/Map;entrySet()Ljava/util/Set;"))
	private Set<Map.Entry<String, Uniform>> ephemera$skipCleanUniformBuffers(Map<String, Uniform> uniforms,
			@Local(index = 5) boolean programChanged) {
		ephemera$bindings = null;
		if (!ephemera$setupDispatch || SharedConstants.IS_RUNNING_IN_IDE) return uniforms.entrySet();
		if (!(lastProgram instanceof GlProgramBindings.Owner owner)) return uniforms.entrySet();
		if (!programChanged
			&& ephemera$setupPass == ephemera$cleanPass
			&& ephemera$cleanRevision == GlStateCache.stateRevision()
			&& ephemera$cleanBatchUboEpoch == ephemera$batchUboEpoch
			&& ephemera$setupPass instanceof GlStateCache.RenderPassState state
			&& !state.ephemera$hasAnyDirtyUniforms()) {
			return Set.of();
		}
		GlProgramBindings plan = owner.ephemera$bindings(uniforms);
		ephemera$bindings = plan;
		return programChanged || !(ephemera$setupPass instanceof DispatchSettings.GlUniformState state)
				|| state.ephemera$hasDirtyUniforms(plan.uniformBufferMask) ? plan.all : plan.textures;
	}

	@Redirect(method = "trySetup", at = @At(value = "INVOKE",
		target = "Lcom/mojang/blaze3d/opengl/GlStateManager;_glUniform1i(II)V"), require = 2)
	private void ephemera$assignSampler(int location, int unit) {
		GlProgramBindings plan = ephemera$bindings;
		int generation = GlStateCache.vaoCacheGeneration();
		if (plan == null || !plan.assigned(location, unit, generation)) {
			GlStateManager._glUniform1i(location, unit);
			if (plan != null) plan.assign(location, unit, generation);
		}
	}

	@Redirect(method = "applyPipelineState", at = @At(value = "INVOKE",
		target = "Lcom/mojang/blaze3d/opengl/GlConst;toGl(Lcom/mojang/blaze3d/platform/BlendFactor;)I"))
	private int ephemera$BlendFactor(com.mojang.blaze3d.platform.BlendFactor state) {
		return GlProgramBindings.FACTOR[state.ordinal()];
	}

	@Redirect(method = "applyPipelineState", at = @At(value = "INVOKE",
		target = "Lcom/mojang/blaze3d/opengl/GlConst;toGl(Lcom/mojang/blaze3d/platform/BlendOp;)I"))
	private int ephemera$BlendOp(com.mojang.blaze3d.platform.BlendOp state) {
		return GlProgramBindings.BLEND[state.ordinal()];
	}

	@Redirect(method = "applyPipelineState", at = @At(value = "INVOKE",
		target = "Lcom/mojang/blaze3d/opengl/GlConst;toGl(Lcom/mojang/blaze3d/platform/PolygonMode;)I"))
	private int ephemera$PolygonMode(com.mojang.blaze3d.platform.PolygonMode state) {
		return GlProgramBindings.POLYGON[state.ordinal()];
	}

	@Redirect(method = "applyPipelineState", at = @At(value = "INVOKE",
		target = "Lcom/mojang/blaze3d/opengl/GlConst;toGl(Lcom/mojang/blaze3d/platform/CompareOp;)I"))
	private int ephemera$CompareOp(com.mojang.blaze3d.platform.CompareOp state) {
		return GlProgramBindings.COMPARE[state.ordinal()];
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
		ephemera$batchUboEpoch++;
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
		ephemera$cleanPass = null;
		ephemera$cleanPipeline = null;
		ephemera$passOpen = false;
	}

	@WrapOperation(
		method = "submitRenderPass",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/opengl/GlStateManager;_glBindFramebuffer(II)V")
	)
	private void ephemera$deferFramebufferUnbind(int target, int framebuffer, Operation<Void> original) {
		if (framebuffer == 0 && target == 36160 && EPHEMERA$PASS_CONTINUITY
			&& DispatchSettings.glDispatch() && !ephemera$hadOpenPass && !VisualsRuntime.externalShadersActive()) {
			int bound = GlStateManager.getFrameBuffer(GL_DRAW_FRAMEBUFFER);
			if (bound != 0) {
				ephemera$deferredFboUnbind = true;
				ephemera$deferredFboId = bound;
				return;
			}
		}
		ephemera$deferredFboUnbind = false;
		original.call(target, framebuffer);
	}
}
