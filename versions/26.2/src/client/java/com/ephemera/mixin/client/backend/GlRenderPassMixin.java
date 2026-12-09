package com.ephemera.mixin.client.backend;

import com.ephemera.core.render.SmallNameSet;
import com.ephemera.render.backend.DispatchSettings;
import com.ephemera.render.backend.GlRenderPassPool;
import com.ephemera.render.backend.GlStateCache;
import com.ephemera.render.backend.RenderPassTextureBinding;
import com.mojang.blaze3d.IndexType;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.opengl.GlRenderPipeline;
import com.mojang.blaze3d.opengl.GlSampler;
import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTextureView;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.ScissorState;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "com.mojang.blaze3d.opengl.GlRenderPass")
abstract class GlRenderPassMixin implements DispatchSettings.GlUniformState, GlStateCache.RenderPassState, GlRenderPassPool.Releasable {
	@Shadow @Final public static boolean VALIDATION;
	@Shadow protected GlRenderPipeline pipeline;
	@Shadow @Final @Mutable protected HashMap<String, GpuBufferSlice> uniforms;
	@Shadow @Final @Mutable protected HashMap<String, Object> samplers;
	@Shadow @Final @Mutable protected Set<String> dirtyUniforms;
	@Shadow @Final @Mutable protected GpuBufferSlice[] vertexBuffers;
	@Shadow @Final protected int colorAttachmentCount;
	@Shadow @Final @Mutable private ScissorState scissorState;
	@Shadow @Final private ScissorState defaultScissorState;
	@Shadow public abstract boolean isScissorEnabled();
	@Shadow public abstract int getScissorX();
	@Shadow public abstract int getScissorY();
	@Shadow public abstract int getScissorWidth();
	@Shadow public abstract int getScissorHeight();

	@Unique private static final HashMap<String, GpuBufferSlice> EPHEMERA_DETACHED_UNIFORMS = new HashMap<>(0);
	@Unique private static final HashMap<String, Object> EPHEMERA_DETACHED_SAMPLERS = new HashMap<>(0);
	@Unique private static final Set<String> EPHEMERA_DETACHED_DIRTY = Set.of();
	@Unique private static final GpuBufferSlice[] EPHEMERA_DETACHED_VERTEX_BUFFERS = new GpuBufferSlice[16];
	// Only closed passes can reach it, so stray post-close scissor writes never touch a live pass.
	@Unique private static final ScissorState EPHEMERA_DETACHED_SCISSOR = new ScissorState();

	@Unique private SmallNameSet ephemera$dirtyDynamicUniforms;
	@Unique private boolean ephemera$pooledUniforms;
	@Unique private boolean ephemera$pooledSamplers;
	@Unique private boolean ephemera$pooledDirty;
	@Unique private boolean ephemera$pooledDynamicDirty;
	@Unique private boolean ephemera$pooledVertexBuffers;
	@Unique private boolean ephemera$poolVertexBuffers;
	@Unique private boolean ephemera$pooledScissor;
	@Unique private boolean ephemera$detached;

	@Unique
	private boolean ephemera$canPool() {
		return RenderSystem.isOnRenderThread()
			&& !VALIDATION
			&& DispatchSettings.glDispatch()
			&& "com.mojang.blaze3d.opengl.GlRenderPass".equals(this.getClass().getName());
	}

	@Redirect(method = "<init>", at = @At(value = "NEW", target = "()Ljava/util/HashMap;", ordinal = 0))
	private HashMap<String, GpuBufferSlice> ephemera$acquireUniformMap() {
		if (ephemera$canPool()) {
			ephemera$pooledUniforms = true;
			return GlRenderPassPool.acquireUniformMap();
		}
		return new HashMap<>();
	}

	@Redirect(method = "<init>", at = @At(value = "NEW", target = "()Ljava/util/HashMap;", ordinal = 1))
	private HashMap<String, Object> ephemera$acquireSamplerMap() {
		if (ephemera$canPool()) {
			ephemera$pooledSamplers = true;
			return GlRenderPassPool.acquireSamplerMap();
		}
		return new HashMap<>();
	}

	@Redirect(method = "<init>", at = @At(value = "NEW", target = "()Lcom/mojang/blaze3d/systems/ScissorState;"))
	private ScissorState ephemera$acquireScissorState() {
		// The constructor immediately overwrites every field via setFrom(defaultScissorState).
		if (ephemera$canPool()) {
			ephemera$pooledScissor = true;
			return GlRenderPassPool.acquireScissorState();
		}
		return new ScissorState();
	}

	@Unique private static final HashSet<String> EPHEMERA_SENTINEL_HASH_SET = new HashSet<>(0);

	@Redirect(method = "<init>", at = @At(value = "NEW", target = "()Ljava/util/HashSet;"))
	private HashSet<String> ephemera$placeholderDirtySet() {
		// Field type is Set<String>, while bytecode NEW constructs HashSet; return a shared
		// never-mutated sentinel here and install the pooled SmallNameSet on PUTFIELD below.
		return EPHEMERA_SENTINEL_HASH_SET;
	}

	@Redirect(
		method = "<init>",
		at = @At(value = "FIELD", target = "Lcom/mojang/blaze3d/opengl/GlRenderPass;dirtyUniforms:Ljava/util/Set;", opcode = 181 /* PUTFIELD */)
	)
	private void ephemera$installDirtySet(@Coerce Object instance, Set<String> ignored) {
		if (ephemera$canPool()) {
			ephemera$pooledDirty = true;
			this.dirtyUniforms = GlRenderPassPool.acquireDirtySet();
		} else {
			this.dirtyUniforms = new HashSet<>();
		}
	}

	@ModifyConstant(method = "<init>", constant = @Constant(intValue = 16))
	private int ephemera$shrinkVertexArray(int length) {
		ephemera$poolVertexBuffers = ephemera$canPool();
		return ephemera$poolVertexBuffers ? 0 : length;
	}

	@Inject(method = "<init>", at = @At("RETURN"))
	private void ephemera$installVertexBuffers(CallbackInfo ci) {
		if (ephemera$poolVertexBuffers) {
			ephemera$pooledVertexBuffers = true;
			this.vertexBuffers = GlRenderPassPool.acquireVertexBuffers(16);
		}
	}

	@Unique
	private void ephemera$ensureAttached() {
		if (!ephemera$detached) {
			return;
		}
		ephemera$detached = false;
		if (uniforms == EPHEMERA_DETACHED_UNIFORMS) {
			uniforms = new HashMap<>();
		}
		if (samplers == EPHEMERA_DETACHED_SAMPLERS) {
			samplers = new HashMap<>();
		}
		if (dirtyUniforms == EPHEMERA_DETACHED_DIRTY) {
			dirtyUniforms = new HashSet<>();
		}
		if (vertexBuffers == EPHEMERA_DETACHED_VERTEX_BUFFERS) {
			vertexBuffers = new GpuBufferSlice[16];
		}
		if (scissorState == EPHEMERA_DETACHED_SCISSOR) {
			ScissorState reattached = new ScissorState();
			reattached.setFrom(defaultScissorState);
			scissorState = reattached;
		}
	}

	@Override
	public void ephemera$releasePassStorage() {
		if (!RenderSystem.isOnRenderThread()) {
			return;
		}
		if (ephemera$pooledUniforms) {
			ephemera$pooledUniforms = false;
			HashMap<String, GpuBufferSlice> released = uniforms;
			uniforms = EPHEMERA_DETACHED_UNIFORMS;
			ephemera$detached = true;
			GlRenderPassPool.releaseUniformMap(released);
		}
		if (ephemera$pooledSamplers) {
			ephemera$pooledSamplers = false;
			HashMap<String, Object> released = samplers;
			samplers = EPHEMERA_DETACHED_SAMPLERS;
			ephemera$detached = true;
			GlRenderPassPool.releaseSamplerMap(released);
		}
		if (ephemera$pooledDirty) {
			ephemera$pooledDirty = false;
			Set<String> released = dirtyUniforms;
			dirtyUniforms = EPHEMERA_DETACHED_DIRTY;
			ephemera$detached = true;
			if (released instanceof SmallNameSet set) {
				GlRenderPassPool.releaseDirtySet(set);
			}
		}
		if (ephemera$pooledVertexBuffers) {
			ephemera$pooledVertexBuffers = false;
			GpuBufferSlice[] released = vertexBuffers;
			vertexBuffers = EPHEMERA_DETACHED_VERTEX_BUFFERS;
			ephemera$detached = true;
			GlRenderPassPool.releaseVertexBuffers(released);
		}
		if (ephemera$pooledScissor) {
			ephemera$pooledScissor = false;
			ScissorState released = scissorState;
			scissorState = EPHEMERA_DETACHED_SCISSOR;
			ephemera$detached = true;
			GlRenderPassPool.releaseScissorState(released);
		}
		if (ephemera$dirtyDynamicUniforms != null) {
			SmallNameSet released = ephemera$dirtyDynamicUniforms;
			ephemera$dirtyDynamicUniforms = null;
			if (ephemera$pooledDynamicDirty) {
				ephemera$pooledDynamicDirty = false;
				GlRenderPassPool.releaseDirtySet(released);
			}
		}
	}

	@Override
	public boolean ephemera$hasDirtyUniforms() {
		return !dirtyUniforms.isEmpty();
	}

	@Override
	public int ephemera$colorAttachmentCount() {
		return colorAttachmentCount;
	}

	@Override
	public void ephemera$applyScissor() {
		if (isScissorEnabled()) {
			GlStateManager._enableScissorTest();
			GlStateManager._scissorBox(getScissorX(), getScissorY(), getScissorWidth(), getScissorHeight());
		} else {
			GlStateManager._disableScissorTest();
		}
	}

	@Redirect(
		method = "setPipeline",
		at = @At(value = "INVOKE", target = "Ljava/util/HashMap;keySet()Ljava/util/Set;")
	)
	private Set<String> ephemera$markDirtyViaForEach(HashMap<String, ?> map) {
		if (map.isEmpty()) {
			return Set.of();
		}
		if (dirtyUniforms instanceof SmallNameSet fastSet) {
			map.forEach(fastSet);
			return Set.of();
		}
		return map.keySet();
	}

	@Redirect(
		method = "setPipeline",
		at = @At(value = "INVOKE", target = "Ljava/util/Set;addAll(Ljava/util/Collection;)Z")
	)
	private boolean ephemera$skipEmptyAddAll(Set<String> target, Collection<String> keys) {
		return !keys.isEmpty() && target.addAll(keys);
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates {@code CallbackInfo} allocations on every texture bind while skipping
	 *         unchanged view+sampler pairs when GL dispatch caching is active.
	 */
	@Overwrite
	public void bindTexture(String name, GpuTextureView view, GpuSampler sampler) {
		ephemera$ensureAttached();
		if (sampler == null) {
			samplers.remove(name);
			dirtyUniforms.add(name);
			return;
		}
		if (DispatchSettings.glDispatch()
				&& samplers.get(name) instanceof RenderPassTextureBinding.OpenGl previous
				&& previous.ephemera$view() == view && previous.ephemera$sampler() == sampler) {
			return;
		}
		samplers.put(name, GlRenderPassPool.createTextureBinding((GlTextureView) view, (GlSampler) sampler));
		dirtyUniforms.add(name);
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates {@code CallbackInfo} and redundant {@code buffer.slice()} allocations when
	 *         comparing whole-buffer uniform bindings.
	 */
	@Overwrite
	public void setUniform(String name, GpuBuffer buffer) {
		ephemera$ensureAttached();
		if (buffer != null && !ephemera$consumeDynamicUniform(name) && DispatchSettings.glDispatch()
				&& DispatchSettings.sameSlice(uniforms.get(name), buffer, 0L, buffer.size())) {
			return;
		}
		uniforms.put(name, buffer.slice());
		dirtyUniforms.add(name);
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates {@code CallbackInfo} allocations on every uniform slice bind.
	 */
	@Overwrite
	public void setUniform(String name, GpuBufferSlice slice) {
		ephemera$ensureAttached();
		if (!ephemera$consumeDynamicUniform(name) && DispatchSettings.glDispatch()
				&& DispatchSettings.sameSlice(uniforms.get(name), slice)) {
			return;
		}
		uniforms.put(name, slice);
		dirtyUniforms.add(name);
	}

	@Unique
	private boolean ephemera$consumeDynamicUniform(String name) {
		return ephemera$dirtyDynamicUniforms != null && ephemera$dirtyDynamicUniforms.remove(name);
	}

	@Inject(method = "drawMultipleIndexed", at = @At("RETURN"))
	private <T> void ephemera$allowUniformRebinds(Collection<RenderPass.Draw<T>> draws, GpuBuffer indexBuffer,
			IndexType indexType, Collection<String> dynamicUniforms, T data, CallbackInfo ci) {
		if (!dynamicUniforms.isEmpty()) {
			if (ephemera$dirtyDynamicUniforms == null) {
				if (RenderSystem.isOnRenderThread()) {
					ephemera$pooledDynamicDirty = true;
					ephemera$dirtyDynamicUniforms = GlRenderPassPool.acquireDirtySet();
				} else {
					ephemera$dirtyDynamicUniforms = new SmallNameSet(8);
				}
			}
			ephemera$dirtyDynamicUniforms.addAll(dynamicUniforms);
		}
	}
}
