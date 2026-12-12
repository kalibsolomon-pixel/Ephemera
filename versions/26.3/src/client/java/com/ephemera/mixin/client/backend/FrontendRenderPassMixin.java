package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.backend.DispatchSettings;
import com.ephemera.render.backend.FrontendPipelineUniforms;
import com.ephemera.render.backend.RenderThreadTextureBindings;
import com.ephemera.render.backend.VulkanRenderPassBridge;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.device.DeviceLimits;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
import com.mojang.renderpearl.frontend.FrontendRenderPipeline;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import org.joml.Vector4fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eliminates RenderPearl frontend overhead shared by both OpenGL and Vulkan on 26.3:
 * <ul>
 *   <li>Every {@code setPipeline}, {@code setUniform}, {@code setVertexBuffer}, and
 *       {@code setIndexBuffer} call is an {@code @Overwrite}, removing the per-call
 *       {@code CallbackInfo} allocation the previous cancellable {@code @Inject(HEAD)} hooks made
 *       (358-398 MB/10s, the #2 Render-thread allocator in the wave8 profile);</li>
 *   <li>No-op rebinds (same pipeline, same uniform value, same vertex/index buffer) return before
 *       vanilla's validation work with zero {@link TextureViewAndSampler} / {@link GpuBufferSlice}
 *       allocations, and repeated {@code setUniform(name, view, sampler)} pairs reuse one record
 *       from {@link RenderThreadTextureBindings#INSTANCE} instead of allocating;</li>
 *   <li>Changed pipelines keep vanilla's exact color target count/format validation and re-upload
 *       uniforms from the tiny L1-resident flat array and per-pipeline
 *       {@link FrontendPipelineUniforms} identity lookup; when caching is off
 *       ({@code STRICT_VALIDATION}, disabled config, unknown backend) the bodies below are the
 *       exact vanilla ones, including the vanilla {@code uniforms} map updates and exception
 *       messages verified against the 26.3 bytecode.</li>
 * </ul>
 */
@Mixin(FrontendRenderPass.class)
abstract class FrontendRenderPassMixin {
	@Shadow @Final private GpuDeviceBackend device;
	@Shadow @Final private RenderPassBackend backend;
	@Shadow @Final private DeviceLimits deviceLimits;
	@Shadow @Final private List<RenderPassDescriptor.Attachment<Optional<Vector4fc>>> colorAttachments;
	@Shadow private FrontendRenderPipeline boundPipeline;
	@Shadow private boolean constantsPushed;
	@Shadow @Final private GpuBufferSlice[] vertexBuffers;
	@Shadow protected GpuBuffer indexBuffer;
	@Shadow @Final protected HashMap<String, Object> uniforms;

	/**
	 * Vanilla's private {@code setUniform(String, Object)}: map update plus pipeline slot upload.
	 * The stub body mirrors vanilla byte for byte so unit tests can run the fallback paths end to
	 * end; Mixin discards it when the real method is present at apply time.
	 */
	@Shadow
	private void setUniform(String string, Object object) {
		if (object == null) {
			uniforms.remove(string);
		} else {
			uniforms.put(string, object);
		}
		FrontendRenderPipeline pipeline = boundPipeline;
		if (pipeline != null) {
			int slot = pipeline.uniformIndices().getOrDefault(string, -1);
			if (slot != -1) {
				backend.setUniform(slot, object);
			}
		}
	}

	// Render-thread 2-deep pool for sequential FrontendRenderPass uniform scratch arrays,
	// eliminating ~10-14 MB/6s of String[16] + Object[16] allocations per pass on MC 26.3.
	@Unique private static final int EPHEMERA$POOL_CAP = 2;
	@Unique private static final String[][] EPHEMERA$NAME_POOL = new String[EPHEMERA$POOL_CAP][];
	@Unique private static final Object[][] EPHEMERA$VAL_POOL = new Object[EPHEMERA$POOL_CAP][];
	@Unique private static int ephemera$poolSize;

	@Unique private boolean ephemera$cacheEnabled;
	@Unique private boolean ephemera$pooledArrays;
	@Unique private int ephemera$minUniformAlign;
	@Unique private IndexType ephemera$indexType;
	@Unique private int ephemera$seenExternalDrawSeq;
	@Unique private String[] ephemera$uNames;
	@Unique private Object[] ephemera$uVals;
	@Unique private int ephemera$uCount;

	@Unique
	private boolean ephemera$syncExternalDraw() {
		if (backend instanceof VulkanRenderPassBridge bridge) {
			int seq = bridge.ephemera$externalDrawSeq();
			if (seq != ephemera$seenExternalDrawSeq) {
				ephemera$seenExternalDrawSeq = seq;
				Arrays.fill(vertexBuffers, null);
				ephemera$indexType = null;
				return true;
			}
			return !bridge.ephemera$isPipelineValid();
		}
		return false;
	}

	@Unique
	private int ephemera$findUniform(String name) {
		String[] names = ephemera$uNames;
		int count = ephemera$uCount;
		for (int i = 0; i < count; i++) {
			if (names[i] == name) {
				return i;
			}
		}
		for (int i = 0; i < count; i++) {
			if (names[i].equals(name)) {
				return i;
			}
		}
		return -1;
	}

	@Unique
	private void ephemera$putUniform(int existingIdx, String name, Object val) {
		if (existingIdx >= 0) {
			ephemera$uVals[existingIdx] = val;
		} else {
			int count = ephemera$uCount;
			if (count == ephemera$uNames.length) {
				int next = count << 1;
				ephemera$uNames = Arrays.copyOf(ephemera$uNames, next);
				ephemera$uVals = Arrays.copyOf(ephemera$uVals, next);
			}
			ephemera$uNames[count] = name;
			ephemera$uVals[count] = val;
			ephemera$uCount = count + 1;
		}
		FrontendRenderPipeline pipe = boundPipeline;
		if (pipe != null) {
			int slot = ((FrontendPipelineUniforms) (Object) pipe).ephemera$findSlot(name);
			if (slot != -1) {
				backend.setUniform(slot, val);
			}
		}
	}

	@Unique
	private void ephemera$removeUniform(int existingIdx, String name) {
		int last = --ephemera$uCount;
		if (existingIdx != last) {
			ephemera$uNames[existingIdx] = ephemera$uNames[last];
			ephemera$uVals[existingIdx] = ephemera$uVals[last];
		}
		ephemera$uNames[last] = null;
		ephemera$uVals[last] = null;
		FrontendRenderPipeline pipe = boundPipeline;
		if (pipe != null) {
			int slot = ((FrontendPipelineUniforms) (Object) pipe).ephemera$findSlot(name);
			if (slot != -1) {
				backend.setUniform(slot, null);
			}
		}
	}

	/**
	 * Reuses the shared render-thread {@link TextureViewAndSampler} record for an identity pair,
	 * falling back to a fresh allocation off the render thread (like the 26.2 GlRenderPassPool).
	 */
	@Unique
	private TextureViewAndSampler ephemera$cachedTextureBinding(GpuTextureView view, GpuSampler sampler) {
		if (RenderSystem.isOnRenderThread()) {
			return (TextureViewAndSampler) RenderThreadTextureBindings.INSTANCE.getOrCreate(view, sampler);
		}
		return new TextureViewAndSampler(view, sampler);
	}

	/**
	 * Re-uploads every pipeline uniform that is present in the flat cache, replacing vanilla's
	 * {@code uniforms.forEach} sweep on pipeline changes. Package-private so unit tests can run it
	 * against a duck stub without constructing the final {@code FrontendRenderPipeline}.
	 */
	@Unique
	void ephemera$reuploadPipelineUniforms(FrontendPipelineUniforms pu) {
		int uCount = ephemera$uCount;
		if (uCount <= 0) {
			return;
		}
		String[] pNames = pu.ephemera$uniformNames();
		int[] pSlots = pu.ephemera$uniformSlots();
		String[] uNames = ephemera$uNames;
		Object[] uVals = ephemera$uVals;
		for (int p = 0, pLen = pNames.length; p < pLen; p++) {
			String pName = pNames[p];
			int found = -1;
			for (int u = 0; u < uCount; u++) {
				if (uNames[u] == pName) {
					found = u;
					break;
				}
			}
			if (found < 0) {
				for (int u = 0; u < uCount; u++) {
					if (uNames[u].equals(pName)) {
						found = u;
						break;
					}
				}
			}
			if (found >= 0) {
				backend.setUniform(pSlots[p], uVals[found]);
			}
		}
	}

	@Inject(method = "<init>", at = @At("RETURN"))
	private void ephemera$initCache(CallbackInfo ci) {
		if (FrontendGpuDevice.STRICT_VALIDATION || backend == null) {
			ephemera$cacheEnabled = false;
			return;
		}
		if (backend instanceof VulkanRenderPass) {
			ephemera$cacheEnabled = EphemeraCommon.config().backendVulkanDispatchCache;
		} else if ("com.mojang.renderpearl.backend.opengl.GlRenderPass".equals(backend.getClass().getName())) {
			ephemera$cacheEnabled = DispatchSettings.glDispatch();
		} else {
			ephemera$cacheEnabled = false;
		}
		if (ephemera$cacheEnabled) {
			ephemera$minUniformAlign = deviceLimits != null ? deviceLimits.minUniformOffsetAlignment() : 1;
			if (RenderSystem.isOnRenderThread()) {
				int top = ephemera$poolSize;
				if (top > 0) {
					top--;
					ephemera$poolSize = top;
					ephemera$uNames = EPHEMERA$NAME_POOL[top];
					ephemera$uVals = EPHEMERA$VAL_POOL[top];
					EPHEMERA$NAME_POOL[top] = null;
					EPHEMERA$VAL_POOL[top] = null;
				} else {
					ephemera$uNames = new String[16];
					ephemera$uVals = new Object[16];
				}
				ephemera$pooledArrays = true;
			} else {
				ephemera$uNames = new String[16];
				ephemera$uVals = new Object[16];
			}
		}
	}

	@Inject(method = "close", at = @At("RETURN"))
	private void ephemera$recycleCacheArrays(CallbackInfo ci) {
		if (!ephemera$pooledArrays) {
			return;
		}
		ephemera$pooledArrays = false;
		ephemera$cacheEnabled = false;
		String[] names = ephemera$uNames;
		Object[] vals = ephemera$uVals;
		int count = ephemera$uCount;
		ephemera$uCount = 0;
		ephemera$uNames = null;
		ephemera$uVals = null;
		if (names != null && vals != null) {
			Arrays.fill(names, 0, Math.min(count, names.length), null);
			Arrays.fill(vals, 0, Math.min(count, vals.length), null);
			if (RenderSystem.isOnRenderThread() && names.length <= 64 && ephemera$poolSize < EPHEMERA$POOL_CAP) {
				int idx = ephemera$poolSize++;
				EPHEMERA$NAME_POOL[idx] = names;
				EPHEMERA$VAL_POOL[idx] = vals;
			}
		}
	}

	/**
	 * @author Ephemera
	 * @reason Zero-alloc replacement for the cancellable HEAD inject: unchanged pipelines return
	 * before vanilla's validation; changed or first pipelines run the exact vanilla validation
	 * (FrontendRenderPipeline instanceof, color attachment count and per-index format checks with
	 * vanilla's exception messages) and re-upload uniforms from the flat cache when caching is
	 * enabled, or through vanilla's uniforms map otherwise.
	 */
	@Overwrite
	public void setPipeline(CompiledRenderPipeline pipeline) {
		FrontendRenderPipeline frontend;
		if (pipeline instanceof FrontendRenderPipeline fe) {
			frontend = fe;
		} else {
			throw new IllegalArgumentException("Pipeline must be instance of FrontendCompiledRenderPipeline");
		}
		if (ephemera$cacheEnabled) {
			boolean externalDirty = ephemera$syncExternalDraw();
			if (!externalDirty && boundPipeline != null && boundPipeline == pipeline) {
				return;
			}
		}
		List<ColorTargetState> targets = frontend.colorTargetStates();
		int nAttach = colorAttachments.size();
		if (targets.size() != nAttach) {
			throw new IllegalStateException("Render pass color attachment count must match pipeline color target state count.");
		}
		for (int i = 0; i < nAttach; i++) {
			RenderPassDescriptor.Attachment<Optional<Vector4fc>> att = colorAttachments.get(i);
			if (att == null) {
				continue;
			}
			ColorTargetState cts = targets.get(i);
			if (cts == null || cts.format() != att.textureView().texture().getFormat()) {
				throw new IllegalStateException("Render pass color attachment " + i + " format doesn't match pipeline format.");
			}
		}
		boundPipeline = frontend;
		backend.setPipeline(frontend.backendRenderPipeline());
		if (ephemera$cacheEnabled) {
			ephemera$reuploadPipelineUniforms((FrontendPipelineUniforms) (Object) frontend);
		} else {
			uniforms.forEach((name, value) -> this.setUniform(name, value));
		}
		constantsPushed = false;
	}

	/**
	 * @author Ephemera
	 * @reason Zero-alloc replacement for the cancellable HEAD inject: both-null clears stay
	 * allocation free, same view/sampler pairs return early reusing the cached record, half-null
	 * pairs fall through to vanilla's exact IllegalArgumentException, and the cache-disabled path
	 * is vanilla's body verbatim.
	 */
	@Overwrite
	public void setUniform(String name, GpuTextureView view, GpuSampler sampler) {
		if (ephemera$cacheEnabled) {
			if (view == null && sampler == null) {
				int idx = ephemera$findUniform(name);
				if (idx >= 0) {
					ephemera$removeUniform(idx, name);
				}
				return;
			}
			if (view != null && sampler != null) {
				int idx = ephemera$findUniform(name);
				if (idx >= 0 && ephemera$uVals[idx] instanceof TextureViewAndSampler prev
						&& prev.view() == view && prev.sampler() == sampler) {
					return;
				}
				ephemera$putUniform(idx, name, ephemera$cachedTextureBinding(view, sampler));
				return;
			}
			// Exactly one of view/sampler is null: fall through to vanilla's IllegalArgumentException.
		}
		if (view != null && sampler != null) {
			this.setUniform(name, (Object) new TextureViewAndSampler(view, sampler));
			return;
		}
		if (view != null || sampler != null) {
			throw new IllegalArgumentException("textureView and sampler must both or neither be null");
		}
		this.setUniform(name, (Object) null);
	}

	/**
	 * @author Ephemera
	 * @reason Zero-alloc replacement for the cancellable HEAD inject: whole-buffer slices that
	 * match the cached value return early without allocating a new {@link GpuBufferSlice}; the
	 * cache-disabled and null-buffer paths keep vanilla's body (including its NPE on null).
	 */
	@Overwrite
	public void setUniform(String name, GpuBuffer buffer) {
		if (ephemera$cacheEnabled && buffer != null) {
			int idx = ephemera$findUniform(name);
			if (idx >= 0 && ephemera$uVals[idx] instanceof GpuBufferSlice prev
					&& DispatchSettings.sameSlice(prev, buffer, 0L, buffer.size())) {
				return;
			}
			ephemera$putUniform(idx, name, buffer.slice());
			return;
		}
		this.setUniform(name, (Object) buffer.slice());
	}

	/**
	 * @author Ephemera
	 * @reason Zero-alloc replacement for the cancellable HEAD inject: same-slice rebinds return
	 * early without allocating; misaligned offsets fall through to the vanilla alignment check so
	 * the exact vanilla IllegalArgumentException is thrown even when the cached alignment and the
	 * device's live alignment disagree; the cache-disabled path is vanilla's body verbatim.
	 */
	@Overwrite
	public void setUniform(String name, GpuBufferSlice slice) {
		if (ephemera$cacheEnabled && slice != null) {
			int idx = ephemera$findUniform(name);
			if (idx >= 0 && ephemera$uVals[idx] instanceof GpuBufferSlice prev
					&& DispatchSettings.sameSlice(prev, slice)) {
				return;
			}
			int align = ephemera$minUniformAlign;
			if (align <= 1 || slice.offset() % align == 0L) {
				ephemera$putUniform(idx, name, slice);
				return;
			}
			// Misaligned per the cached alignment: fall through to the vanilla check, which
			// throws the exact vanilla message when the live alignment agrees.
		}
		int align = this.device.getDeviceInfo().limits().minUniformOffsetAlignment();
		if (slice.offset() % align > 0L) {
			throw new IllegalArgumentException("Uniform buffer offset must be aligned to " + align);
		}
		if (ephemera$cacheEnabled) {
			ephemera$putUniform(ephemera$findUniform(name), name, slice);
			return;
		}
		this.setUniform(name, (Object) slice);
	}

	/**
	 * @author Ephemera
	 * @reason Zero-alloc replacement for the cancellable HEAD inject: null-to-null and
	 * same-buffer/same-offset rebinds return early (a stored slot was already validated, so the
	 * skipped vanilla USAGE_VERTEX and closed checks cannot newly fail); every other call runs the
	 * exact vanilla validation with vanilla's exception messages, array store, and backend call.
	 */
	@Overwrite
	public void setVertexBuffer(int slot, GpuBufferSlice slice) {
		if (ephemera$cacheEnabled && slot >= 0 && slot < 16 && !ephemera$syncExternalDraw()) {
			GpuBufferSlice prev = vertexBuffers[slot];
			if (slice == null) {
				if (prev == null) {
					return;
				}
			} else if (prev != null && !slice.buffer().isClosed()
					&& prev.buffer() == slice.buffer() && prev.offset() == slice.offset()) {
				return;
			}
		}
		if (slot < 0 || slot >= 16) {
			throw new IllegalArgumentException("Vertex buffer slot is out of range: " + slot);
		}
		if (slice != null && slice.buffer().isClosed()) {
			throw new IllegalStateException("Vertex buffer at slot " + slot + " has been closed!");
		}
		if (slice != null && (slice.buffer().usage() & GpuBuffer.USAGE_VERTEX) == 0) {
			throw new IllegalStateException("Vertex buffer at slot " + slot + " doesn't have GpuBuffer.USAGE_VERTEX flag!");
		}
		vertexBuffers[slot] = slice;
		backend.setVertexBuffer(slot, slice);
	}

	/**
	 * @author Ephemera
	 * @reason Zero-alloc replacement for the cancellable HEAD inject: unchanged index buffer and
	 * type pairs return early; otherwise vanilla's unconditional field store and backend call run
	 * exactly as written (vanilla validates nothing here).
	 */
	@Overwrite
	public void setIndexBuffer(GpuBuffer buffer, IndexType type) {
		if (ephemera$cacheEnabled && !ephemera$syncExternalDraw() && indexBuffer == buffer && ephemera$indexType == type) {
			return;
		}
		ephemera$indexType = type;
		indexBuffer = buffer;
		backend.setIndexBuffer(buffer, type);
	}
}
