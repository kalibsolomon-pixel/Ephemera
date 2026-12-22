package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.DispatchSettings;
import com.ephemera.render.backend.GlPassReuse;
import java.util.Arrays;
import org.spongepowered.asm.mixin.Mutable;
import com.mojang.blaze3d.systems.ScissorState;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.opengl.GlRenderPipeline;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import it.unimi.dsi.fastutil.booleans.BooleanList;
import it.unimi.dsi.fastutil.objects.ReferenceList;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * 26.3 OpenGL render-pass dirty-flag deduplication: avoids needlessly marking pipelines,
 * slot-indexed uniforms/samplers, index buffers, and scissor rectangles dirty when values are
 * unchanged, using {@code @Overwrite} to eliminate per-call {@code CallbackInfo} allocations.
 */
@Mixin(targets = "com.mojang.renderpearl.backend.opengl.GlRenderPass")
abstract class GlRenderPassMixin implements GlPassReuse {
	@Shadow protected GlRenderPipeline pipeline;
	@Shadow protected boolean vertexBufferDirty;
	@Shadow protected GpuBuffer indexBuffer;
	@Shadow protected IndexType indexType;
	@Shadow protected boolean indexBufferDirty;
	@Shadow @Final @Mutable private ScissorState defaultScissorState;
	@Shadow @Final private ScissorState scissorState;
	@Shadow protected boolean scissorStateDirty;
	@Shadow @Final protected ReferenceList<Object> uniforms;
	@Shadow @Final protected BooleanList dirtyUniforms;
	@Shadow protected boolean anyUniformDirty;
	@Shadow @Final protected GpuBufferSlice[] vertexBuffers;
	@Shadow protected GpuBufferSlice pushConstants;
	@Shadow protected boolean pushConstantsDirty;
	@Shadow @Final @Mutable protected int colorAttachmentCount;

	@Override
	public void ephemera$begin(int colors, ScissorState scissor) {
		colorAttachmentCount = colors;
		defaultScissorState = scissor;
		scissorState.setFrom(scissor);
		scissorStateDirty = true;
	}

	@Override
	public void ephemera$clear() {
		pipeline = null;
		Arrays.fill(vertexBuffers, null);
		vertexBufferDirty = true;
		indexBuffer = null;
		indexType = IndexType.INT;
		indexBufferDirty = false;
		uniforms.clear();
		dirtyUniforms.clear();
		anyUniformDirty = false;
		pushConstants = null;
		pushConstantsDirty = false;
	}

	/**
	 * @author Ephemera
	 * @reason Zero-allocation pipeline deduplication without per-call {@code CallbackInfo}.
	 */
	@Overwrite
	public void setPipeline(BackendRenderPipeline requested) {
		if (!(requested instanceof GlRenderPipeline glPipeline)) {
			throw new IllegalArgumentException("Pipeline must be instance of GlRenderPipeline");
		}
		if (DispatchSettings.glDispatch() && pipeline != null && pipeline == glPipeline) {
			return;
		}
		if (pipeline == null || pipeline != glPipeline) {
			int count = glPipeline.program().uniformCount();
			uniforms.clear();
			uniforms.size(count);
			dirtyUniforms.clear();
			dirtyUniforms.size(count);
			for (int i = 0; i < count; i++) {
				dirtyUniforms.set(i, true);
			}
			anyUniformDirty = true;
		}
		pipeline = glPipeline;
		vertexBufferDirty = true;
		indexBufferDirty = indexBuffer != null;
	}

	/**
	 * @author Ephemera
	 * @reason Zero-allocation uniform deduplication without per-call {@code CallbackInfo}.
	 */
	@Overwrite
	public void setUniform(int slot, Object value) {
		if (DispatchSettings.glDispatch() && slot >= 0 && slot < uniforms.size() && !dirtyUniforms.getBoolean(slot)) {
			Object prev = uniforms.get(slot);
			if (prev == value) {
				return;
			}
			if (prev instanceof GpuBufferSlice p && value instanceof GpuBufferSlice n && DispatchSettings.sameSlice(p, n)) {
				return;
			}
			if (prev instanceof TextureViewAndSampler p && value instanceof TextureViewAndSampler n
					&& p.view() == n.view() && p.sampler() == n.sampler()) {
				return;
			}
		}
		uniforms.set(slot, value);
		dirtyUniforms.set(slot, true);
		anyUniformDirty = true;
	}

	/**
	 * @author Ephemera
	 * @reason Zero-allocation index buffer deduplication without per-call {@code CallbackInfo}.
	 */
	@Overwrite
	public void setIndexBuffer(GpuBuffer buffer, IndexType type) {
		if (DispatchSettings.glDispatch() && !indexBufferDirty && indexBuffer == buffer && indexType == type) {
			return;
		}
		indexBuffer = buffer;
		indexType = type;
		indexBufferDirty = true;
	}

	/**
	 * @author Ephemera
	 * @reason Zero-allocation scissor deduplication without per-call {@code CallbackInfo}.
	 */
	@Overwrite
	public void enableScissor(int x, int y, int width, int height) {
		if (DispatchSettings.glDispatch() && !scissorStateDirty && scissorState.enabled()
				&& scissorState.x() == x && scissorState.y() == y
				&& scissorState.width() == width && scissorState.height() == height) {
			return;
		}
		scissorState.enable(x, y, width, height);
		scissorStateDirty = true;
	}

	/**
	 * @author Ephemera
	 * @reason Zero-allocation scissor reset deduplication without per-call {@code CallbackInfo}.
	 */
	@Overwrite
	public void disableScissor() {
		if (DispatchSettings.glDispatch() && !scissorStateDirty
				&& scissorState.enabled() == defaultScissorState.enabled()
				&& (!scissorState.enabled()
					|| (scissorState.x() == defaultScissorState.x()
						&& scissorState.y() == defaultScissorState.y()
						&& scissorState.width() == defaultScissorState.width()
						&& scissorState.height() == defaultScissorState.height()))) {
			return;
		}
		scissorState.setFrom(defaultScissorState);
		scissorStateDirty = true;
	}
}
