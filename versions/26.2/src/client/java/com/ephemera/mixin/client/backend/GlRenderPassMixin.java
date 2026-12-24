package com.ephemera.mixin.client.backend;

import com.ephemera.core.render.SmallNameSet;
import com.ephemera.render.backend.DispatchSettings;
import com.ephemera.render.backend.GlRenderPassBridge;
import com.ephemera.render.backend.GlRenderPassPool;
import com.ephemera.render.backend.GlStateCache;
import com.ephemera.render.backend.RenderPassTextureBinding;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.IndexType;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.opengl.GlCommandEncoder;
import com.mojang.blaze3d.opengl.GlDevice;
import com.mojang.blaze3d.opengl.GlRenderPass;
import com.mojang.blaze3d.opengl.GlRenderPipeline;
import com.mojang.blaze3d.opengl.GlSampler;
import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.GlTextureView;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.ScissorState;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.ArrayList;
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
abstract class GlRenderPassMixin implements DispatchSettings.GlUniformState, GlStateCache.RenderPassState, GlRenderPassPool.Releasable, GlRenderPassBridge {
	@Shadow @Final public static boolean VALIDATION;
	@Shadow @Final private GlCommandEncoder encoder;
	@Shadow @Final private GlDevice device;
	@Shadow @Final @Mutable private boolean hasDepthTexture;
	@Shadow protected GlRenderPipeline pipeline;
	@Shadow @Final @Mutable protected HashMap<String, GpuBufferSlice> uniforms;
	@Shadow @Final @Mutable protected HashMap<String, Object> samplers;
	@Shadow @Final @Mutable protected Set<String> dirtyUniforms;
	@Shadow @Final @Mutable protected GpuBufferSlice[] vertexBuffers;
	@Shadow protected boolean vertexBufferDirty;
	@Shadow protected GpuBuffer indexBuffer;
	@Shadow protected IndexType indexType;
	@Shadow @Final @Mutable protected int colorAttachmentCount;
	@Shadow @Final @Mutable private ScissorState scissorState;
	@Shadow @Final @Mutable private ScissorState defaultScissorState;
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
	@Unique private long ephemera$registeredMask;
	@Unique private ArrayList<String> ephemera$otherNames;
	@Unique private boolean ephemera$pooledUniforms;
	@Unique private boolean ephemera$pooledSamplers;
	@Unique private boolean ephemera$pooledDirty;
	@Unique private boolean ephemera$pooledDynamicDirty;
	@Unique private boolean ephemera$pooledVertexBuffers;
	@Unique private boolean ephemera$poolVertexBuffers;
	@Unique private boolean ephemera$pooledScissor;
	@Unique private boolean ephemera$detached;
	@Unique private boolean ephemera$scissorDirty = true;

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
	public boolean ephemera$tryParkForReuse() {
		if (!RenderSystem.isOnRenderThread()
			|| VALIDATION
			|| !DispatchSettings.glDispatch()
			|| ephemera$detached
			|| ((Object) this).getClass() != GlRenderPass.class
			|| !((Object) this.encoder instanceof GlRenderPassBridge.EncoderPool pool)) {
			return false;
		}
		if (!pool.ephemera$parkRenderPass((GlRenderPass) (Object) this)) {
			return false;
		}
		this.pipeline = null;
		this.vertexBufferDirty = true;
		this.indexBuffer = null;
		this.indexType = IndexType.INT;
		this.uniforms.clear();
		this.samplers.clear();
		this.dirtyUniforms.clear();
		ephemera$clearRegistered();
		Arrays.fill(this.vertexBuffers, null);
		this.scissorState.disable();
		this.defaultScissorState = EPHEMERA_DETACHED_SCISSOR;
		if (this.ephemera$dirtyDynamicUniforms != null) {
			this.ephemera$dirtyDynamicUniforms.clear();
		}
		return true;
	}

	@Override
	public boolean ephemera$tryReinit(
		GlCommandEncoder enc,
		GlDevice dev,
		boolean depth,
		int colorCount,
		ScissorState defaultScissor
	) {
		if (enc != this.encoder || dev != this.device || VALIDATION || ephemera$detached
			|| ((Object) this).getClass() != GlRenderPass.class) {
			return false;
		}
		this.hasDepthTexture = depth;
		this.colorAttachmentCount = colorCount;
		this.defaultScissorState = defaultScissor;
		this.scissorState.setFrom(defaultScissor);
		this.pipeline = null;
		this.vertexBufferDirty = true;
		this.indexBuffer = null;
		this.indexType = IndexType.INT;
		this.ephemera$scissorDirty = true;
		return true;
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
		ephemera$clearRegistered();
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
	public boolean ephemera$hasDirtyUniforms(long uniformBufferMask) {
		return dirtyUniforms instanceof SmallNameSet dirty
			? dirty.mayIntersect(uniformBufferMask) : !dirtyUniforms.isEmpty();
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

	@Override
	public boolean ephemera$isCleanForSetup(Object expectedPipeline) {
		return expectedPipeline != null
			&& this.pipeline == expectedPipeline
			&& !this.ephemera$scissorDirty
			&& this.dirtyUniforms.isEmpty();
	}

	@Override
	public Object ephemera$currentPipeline() {
		return this.pipeline;
	}

	@Override
	public void ephemera$markScissorClean() {
		this.ephemera$scissorDirty = false;
	}

	@Override
	public boolean ephemera$hasAnyDirtyUniforms() {
		return !this.dirtyUniforms.isEmpty();
	}

	@Inject(method = {"enableScissor", "disableScissor"}, at = @At("HEAD"))
	private void ephemera$markScissorDirty(CallbackInfo ci) {
		this.ephemera$scissorDirty = true;
	}

	@WrapOperation(
		method = "setPipeline",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/opengl/GlDevice;getOrCompilePipeline(Lcom/mojang/blaze3d/pipeline/RenderPipeline;)Lcom/mojang/blaze3d/opengl/GlRenderPipeline;")
	)
	private GlRenderPipeline ephemera$skipSamePipelineLookup(GlDevice dev, com.mojang.blaze3d.pipeline.RenderPipeline requested,
			Operation<GlRenderPipeline> original) {
		GlRenderPipeline current = this.pipeline;
		if (current != null && current.info() == requested && !VALIDATION && DispatchSettings.glDispatch()) {
			return current;
		}
		return original.call(dev, requested);
	}

	@Redirect(
		method = "setPipeline",
		at = @At(value = "INVOKE", target = "Ljava/util/HashMap;keySet()Ljava/util/Set;")
	)
	private Set<String> ephemera$pipelineBindings(HashMap<String, ?> map) {
		if (dirtyUniforms instanceof SmallNameSet dirty && DispatchSettings.glDispatch()) {
			// Vanilla visits uniforms then samplers. The registration set covers their union.
			if (map == uniforms) {
				dirty.addMask(ephemera$registeredMask);
				if (ephemera$otherNames != null) GlRenderPassPool.replayOtherNames(dirty, ephemera$otherNames);
			}
			return Set.of();
		}
		return map.keySet();
	}

	@Unique
	private void ephemera$clearRegistered() {
		ephemera$registeredMask = 0;
		if (ephemera$otherNames != null) ephemera$otherNames.clear();
	}

	@Unique
	private void ephemera$bindingChanged(String name, boolean bound) {
		if (!(dirtyUniforms instanceof SmallNameSet dirty)) {
			dirtyUniforms.add(name);
			return;
		}
		long bit = SmallNameSet.bit(name);
		if (bit != 0) {
			dirty.addMask(bit);
			if (bound) ephemera$registeredMask |= bit;
			else ephemera$registeredMask &= ~bit;
		} else {
			dirty.add(name);
			if (bound) {
				if (ephemera$otherNames == null) ephemera$otherNames = new ArrayList<>(4);
				if (!ephemera$otherNames.contains(name)) ephemera$otherNames.add(name);
			} else if (ephemera$otherNames != null) {
				ephemera$otherNames.remove(name);
			}
		}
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
			ephemera$bindingChanged(name, uniforms.containsKey(name));
			return;
		}
		if (!VALIDATION && DispatchSettings.glDispatch()
				&& samplers.get(name) instanceof RenderPassTextureBinding.OpenGl previous
				&& previous.ephemera$view() == view && previous.ephemera$sampler() == sampler) {
			return;
		}
		samplers.put(name, GlRenderPassPool.createTextureBinding((GlTextureView) view, (GlSampler) sampler));
		ephemera$bindingChanged(name, true);
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates {@code CallbackInfo} and redundant {@code buffer.slice()} allocations when
	 *         comparing whole-buffer uniform bindings.
	 */
	@Overwrite
	public void setUniform(String name, GpuBuffer buffer) {
		ephemera$ensureAttached();
		if (buffer != null && !ephemera$consumeDynamicUniform(name) && !VALIDATION && DispatchSettings.glDispatch()
				&& DispatchSettings.sameSlice(uniforms.get(name), buffer, 0L, buffer.size())) {
			return;
		}
		uniforms.put(name, buffer.slice());
		ephemera$bindingChanged(name, true);
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates {@code CallbackInfo} allocations on every uniform slice bind.
	 */
	@Overwrite
	public void setUniform(String name, GpuBufferSlice slice) {
		ephemera$ensureAttached();
		if (!ephemera$consumeDynamicUniform(name) && !VALIDATION && DispatchSettings.glDispatch()
				&& DispatchSettings.sameSlice(uniforms.get(name), slice)) {
			return;
		}
		uniforms.put(name, slice);
		ephemera$bindingChanged(name, true);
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
