package com.ephemera.render.instancing;

import com.ephemera.core.render.InstanceRecordLayout;
import com.ephemera.core.render.ParticleSnapshotLayout;
import com.ephemera.mixin.client.fastwrite.QuadParticleStorageAccess;
import com.ephemera.render.culling.QuadParticleStateDirectAccess;
import com.ephemera.render.instancing.InstanceBuffers.Slot;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.ScissorState;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.feature.QuadParticleFeatureRenderer;
import net.minecraft.client.renderer.oit.OitPipelineSet;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.rendertype.LayeringTransform;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.TextureTransform;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL31;
import org.lwjgl.system.MemoryUtil;

/**
 * GPU side of instanced models and snapshot particles for Minecraft 26.3 (RenderPearl).
 *
 * <p>Instanced pipelines copy the vanilla pipeline (fragment shader, defines, blend, depth, cull,
 * bind groups) and swap only the vertex shader and vertex format. Per-instance data lives in
 * {@code RGBA32_UINT} texel buffers. OpenGL binds a texel buffer with {@code glTexBuffer} over the
 * whole buffer while Vulkan builds a ranged view, so the complete buffer is always bound and a
 * uniform supplies the texel base; draws always pass {@code firstInstance = 0}, which keeps
 * {@code gl_InstanceIndex} identical on both backends (OpenGL runs the SPIR-V through SPIRV-Cross).
 * Buffers are sized within the device's texel buffer limit and retired by submit index.
 * Draws go into the pass the feature dispatcher supplies,
 * using the OIT stage's pipeline when one is given.
 */
public final class InstancedGpu {
	private static final Identifier ENTITY_VERTEX = Identifier.withDefaultNamespace("core/entity");
	private static final Identifier PARTICLE_VERTEX = Identifier.withDefaultNamespace("core/particle");
	private static final Identifier INSTANCED_ENTITY_VERTEX = Identifier.fromNamespaceAndPath("ephemera", "core/instanced_entity");
	private static final Identifier INSTANCED_PARTICLE_VERTEX = Identifier.fromNamespaceAndPath("ephemera", "core/instanced_particle");
	private static final OitStage[] OIT_STAGES = OitStage.values();
	private static final Supplier<String> MODEL_DEBUG_GROUP = () -> "Ephemera instanced models";

	public static final VertexFormat MODEL_GEOMETRY = VertexFormat.builder(0)
		.addAttribute("Position", GpuFormat.RGB32_FLOAT)
		.addAttribute("UV0", GpuFormat.RG32_FLOAT)
		.addAttribute("PartFace", GpuFormat.RG16_SINT)
		.build();
	private static final BindGroupLayout MODEL_LAYOUT = BindGroupLayout.builder()
		.withUniform("EphemeraInstanceInfo", UniformType.UNIFORM_BUFFER)
		.withUniform("EphemeraInstances", UniformType.TEXEL_BUFFER, GpuFormat.RGBA32_UINT)
		.build();
	private static final BindGroupLayout PARTICLE_LAYOUT = BindGroupLayout.builder()
		.withUniform("EphemeraParticleInfo", UniformType.UNIFORM_BUFFER)
		.withUniform("EphemeraParticleRecords", UniformType.TEXEL_BUFFER, GpuFormat.RGBA32_UINT)
		.withUniform("EphemeraParticleIndices", UniformType.TEXEL_BUFFER, GpuFormat.R32_UINT)
		.build();

	static final int MODEL_INFO_BYTES = 16;
	private static final int PARTICLE_INFO_BYTES = 64;
	private static final com.ephemera.core.render.RenderTypeMemo<RenderType, Integer> CLASSES = new com.ephemera.core.render.RenderTypeMemo<>();
	private static final com.ephemera.core.render.RenderTypeMemo<RenderType, Boolean> STATIC_PREPARABLE = new com.ephemera.core.render.RenderTypeMemo<>();
	private static final IdentityHashMap<RenderPipeline, Object> MODEL_PIPELINES = new IdentityHashMap<>();
	private static final IdentityHashMap<RenderPipeline, Object> PARTICLE_PIPELINES = new IdentityHashMap<>();
	private static final Object FAILED = new Object();

	private static @Nullable GpuBuffer arena;
	private static long arenaVersion;
	private static GpuBufferSlice arenaSlice;
	private static int maxTexels;
	private static String backend = "";
	private static int uniformAlign = 256;

	private InstancedGpu() {}

	// --- capabilities ---------------------------------------------------------------------------

	public static boolean available() {
		if (!RenderSystem.isOnRenderThread()) {
			return false;
		}
		GpuDevice device = RenderSystem.tryGetDevice();
		if (device == null) {
			return false;
		}
		if (maxTexels == 0) {
			backend = device.getDeviceInfo().backendName();
			uniformAlign = Math.max(16, device.getDeviceInfo().limits().minUniformOffsetAlignment());
			// Vulkan keeps the guaranteed minimum (1 MiB of RGBA32 texels per buffer); OpenGL reports its limit.
			int limit = InstanceRecordLayout.MIN_MAX_TEXELS;
			if (!"Vulkan".equals(backend)) {
				try {
					limit = Math.max(limit, GL11.glGetInteger(GL31.GL_MAX_TEXTURE_BUFFER_SIZE));
				} catch (Throwable ignored) {
					limit = InstanceRecordLayout.MIN_MAX_TEXELS;
				}
			}
			maxTexels = Math.min(limit, 1 << 22);
		}
		return true;
	}

	/** Texels one instance buffer may hold; the whole buffer is bound as one texel view. */
	public static int maxInstanceTexels() {
		return maxTexels == 0 ? InstanceRecordLayout.MIN_MAX_TEXELS : maxTexels;
	}

	public static int maxParticleRecords() {
		return maxInstanceTexels() / ParticleSnapshotLayout.RECORD_TEXELS;
	}

	public static String backendName() {
		return backend;
	}

	/**
	 * True when a model cycle can still get its instance buffer: a few slots stay free for the
	 * particle and snapshot uploads that may run before the cycle's first draw.
	 */
	public static boolean hasUploadCapacity() {
		return InstanceBuffers.hasUploadCapacity();
	}

	/** Resource reload: shaders and render types may have changed. */
	public static void onResourceReload() {
		CLASSES.clear();
		STATIC_PREPARABLE.clear();
		MODEL_PIPELINES.clear();
		PARTICLE_PIPELINES.clear();
		ModelInstancing.clearDispatch();
		ModelGeometryCache.requestClear();
		if (RenderSystem.isOnRenderThread() && RenderSystem.tryGetDevice() != null) {
			if (arena != null) {
				InstanceBuffers.retireArena(arena);
				arena = null;
				arenaSlice = null;
				arenaVersion = 0L;
			}
			InstanceBuffers.trimFree();
		}
	}

	/** World unload (outside any render pass): retire geometry arena and free idle GPU buffers. */
	public static void onWorldUnload() {
		ModelInstancing.clearDispatch();
		ModelGeometryCache.requestClear();
		if (RenderSystem.isOnRenderThread() && RenderSystem.tryGetDevice() != null) {
			if (ParticleGpuFrame.gpu != null) finishParticles();
			if (arena != null) {
				InstanceBuffers.retireArena(arena);
				arena = null;
				arenaSlice = null;
				arenaVersion = 0L;
			}
			InstanceBuffers.onWorldUnload();
		}
	}

	// --- pipelines ------------------------------------------------------------------------------

	/** {@link ModelInstancing#ORDER_SENSITIVE}, {@link ModelInstancing#CPU_ONLY} or {@link ModelInstancing#INSTANCEABLE}. */
	public static int classify(RenderType renderType) {
		Integer cached = CLASSES.get(renderType);
		if (cached != null) {
			return cached;
		}
		int kind = computeClass(renderType);
		CLASSES.put(renderType, kind);
		return kind;
	}

	/**
	 * Deduplicates {@link RenderType#prepare()} within a single {@link ModelInstancing.Cycle}
	 * while model-view matrix and scissor state remain unchanged, strictly for render types with
	 * static default texture/layering transforms and no dynamic sampler suppliers.
	 */
	static PreparedRenderType prepareModelRenderType(ModelInstancing.Cycle cycle, RenderType renderType) {
		if (!isStaticPreparable(renderType) || RenderSystem.getScissorStateForRenderTypeDraws().enabled()) {
			return renderType.prepare();
		}
		org.joml.Matrix4f mv = RenderSystem.getModelViewStack();
		if (!cycle.preparedModelViewValid || !cycle.preparedModelView.equals(mv)) {
			cycle.preparedModelView.set(mv);
			cycle.preparedModelViewValid = true;
			cycle.preparedTypes.clear();
		}
		PreparedRenderType cached = cycle.preparedTypes.get(renderType);
		if (cached != null && !cached.scissorState().enabled()) {
			return cached;
		}
		PreparedRenderType prepared = renderType.prepare();
		if (!prepared.scissorState().enabled()) {
			cycle.preparedTypes.put(renderType, prepared);
		}
		return prepared;
	}

	private static boolean isStaticPreparable(RenderType renderType) {
		Boolean cached = STATIC_PREPARABLE.get(renderType);
		if (cached != null) {
			return cached;
		}
		RenderSetup state = renderType.state;
		boolean ok = state != null
			&& state.textureTransform == TextureTransform.DEFAULT_TEXTURING
			&& state.layeringTransform == LayeringTransform.NO_LAYERING;
		if (ok && state.textures != null) {
			for (RenderSetup.TextureBinding binding : state.textures.values()) {
				if (binding == null || (binding.sampler() != null && binding.sampler().get() != null)) {
					ok = false;
					break;
				}
			}
		}
		STATIC_PREPARABLE.put(renderType, ok);
		return ok;
	}

	/**
	 * 26.3 draws blended models in order-independent stages and glint inside the base shader, so the
	 * separate paths of 26.2 do not apply. Such layers stay on the CPU with their whole group.
	 */
	static boolean drawsBlendedModels() {
		return false;
	}

	static boolean opaqueTexels(RenderType renderType, long stamp) {
		return false;
	}

	/** Dispatch preflight only inspects state. Pipeline derivation belongs to eligible groups. */
	static boolean isOrderSensitive(RenderType renderType) {
		Integer kind = CLASSES.get(renderType);
		return kind != null ? kind == ModelInstancing.ORDER_SENSITIVE
			: isOrderSensitive(renderType, modelPipeline(renderType));
	}

	private static @Nullable RenderPipeline modelPipeline(RenderType renderType) {
		return renderType.pipeline();
	}

	private static boolean isOrderSensitive(RenderType renderType, @Nullable RenderPipeline pipeline) {
		return renderType.isOutline() || renderType.hasBlending() || renderType.sortOnUpload()
			|| (pipeline != null && orderSensitive(pipeline));
	}

	private static int computeClass(RenderType renderType) {
		RenderPipeline pipeline = modelPipeline(renderType);
		if (isOrderSensitive(renderType, pipeline)) return ModelInstancing.ORDER_SENSITIVE;
		if (pipeline == null) return ModelInstancing.CPU_ONLY;
		if (renderType.format() != DefaultVertexFormat.ENTITY || renderType.primitiveTopology() != PrimitiveTopology.QUADS) {
			return ModelInstancing.CPU_ONLY;
		}
		return instancedModelPipeline(pipeline) != null ? ModelInstancing.INSTANCEABLE : ModelInstancing.CPU_ONLY;
	}

	private static boolean orderSensitive(RenderPipeline pipeline) {
		DepthStencilState depth = pipeline.getDepthStencilState();
		return depth != null && (depth.depthTest() == CompareOp.EQUAL
			|| depth.depthBiasConstant() != 0f || depth.depthBiasScaleFactor() != 0f);
	}

	static @Nullable RenderPipeline instancedModelPipeline(RenderPipeline base) {
		return derive(MODEL_PIPELINES, base, ENTITY_VERTEX, DefaultVertexFormat.ENTITY, INSTANCED_ENTITY_VERTEX,
			MODEL_GEOMETRY, MODEL_LAYOUT, "instanced_model");
	}

	static @Nullable RenderPipeline instancedParticlePipeline(RenderPipeline base) {
		return derive(PARTICLE_PIPELINES, base, PARTICLE_VERTEX, DefaultVertexFormat.PARTICLE, INSTANCED_PARTICLE_VERTEX,
			null, PARTICLE_LAYOUT, "instanced_particle");
	}

	/** True when this layer's instanced particle pipeline compiled, for every OIT stage it may draw in. */
	public static boolean particleLayerReady(SingleQuadParticle.Layer layer) {
		if (instancedParticlePipeline(layer.pipeline()) == null) {
			return false;
		}
		OitPipelineSet oit = layer.oitPipelineSet();
		if (oit != null) {
			for (OitStage stage : OIT_STAGES) {
				if (instancedParticlePipeline(oit.getPipeline(stage)) == null) {
					return false;
				}
			}
		}
		return true;
	}

	/** The pipeline vanilla would draw {@code layer} with in {@code stage}, or {@code null} if it would throw. */
	private static @Nullable RenderPipeline particleBasePipeline(SingleQuadParticle.Layer layer, @Nullable OitStage stage) {
		if (stage == null) {
			return layer.pipeline();
		}
		OitPipelineSet oit = layer.oitPipelineSet();
		return oit != null ? oit.getPipeline(stage) : null;
	}

	/**
	 * True when {@code bindings} reads only {@code format}, from vertex buffer 0. RenderPearl keeps one
	 * slot per vertex buffer (unused slots are {@code null}), not one entry per bound format.
	 */
	static boolean onlyBinding(List<VertexFormat> bindings, VertexFormat format) {
		if (bindings.isEmpty() || !format.equals(bindings.get(0))) {
			return false;
		}
		for (int i = 1, n = bindings.size(); i < n; i++) {
			if (bindings.get(i) != null) {
				return false;
			}
		}
		return true;
	}

	/** Vertex bindings shaped like the vanilla pipeline's: the vanilla slot count with only slot 0 set. */
	static VertexFormat[] bindingsLike(List<VertexFormat> vanilla, @Nullable VertexFormat geometry) {
		VertexFormat[] formats = new VertexFormat[vanilla.size()];
		formats[0] = geometry;
		return formats;
	}

	private static @Nullable RenderPipeline derive(IdentityHashMap<RenderPipeline, Object> cache, RenderPipeline base,
			Identifier expectedVertex, VertexFormat expectedFormat, Identifier vertex, @Nullable VertexFormat geometry,
			BindGroupLayout extra, String tag) {
		Object cached = cache.get(base);
		if (cached != null) {
			return cached == FAILED ? null : (RenderPipeline) cached;
		}
		RenderPipeline derived = null;
		try {
			List<VertexFormat> bindings = base.getVertexFormatBindings();
			Map<ShaderType, Identifier> shaders = base.getShaders();
			if (expectedVertex.equals(shaders.get(ShaderType.VERTEX)) && onlyBinding(bindings, expectedFormat)
					&& base.getPrimitiveTopology() == PrimitiveTopology.QUADS && base.pushConstantSize() == 0) {
				VertexFormat[] formats = bindingsLike(bindings, geometry);
				List<BindGroupLayout> layouts = new ArrayList<>(base.getBindGroupLayouts());
				layouts.add(extra);
				Map<ShaderType, Identifier> stages = new EnumMap<>(ShaderType.class);
				stages.putAll(shaders);
				stages.put(ShaderType.VERTEX, vertex);
				Identifier location = Identifier.fromNamespaceAndPath("ephemera",
					tag + "/" + base.getLocation().getNamespace() + "/" + base.getLocation().getPath());
				RenderPipeline candidate = new RenderPipeline(location, stages, base.getShaderDefines(), layouts,
					base.getColorTargetStates().toArray(new ColorTargetState[0]), base.getDepthStencilState(),
					base.getPolygonMode(), base.isCull(), formats, base.getPrimitiveTopology(), 0, base.getSortKey()) {};
				// Compiles synchronously; a shader or layout error throws and keeps the CPU path.
				if (RenderSystem.getCompiledPipeline(candidate) != null) {
					derived = candidate;
				} else {
					InstancingPolicy.pipelineUnavailable(tag, base.getLocation().toString(), null);
				}
			}
		} catch (Throwable t) {
			InstancingPolicy.pipelineUnavailable(tag, base.getLocation().toString(), t);
			derived = null;
		}
		if (derived == null && InstancingPolicy.TRACE) {
			InstancingPolicy.trace(tag + ": no variant of " + base.getLocation());
		}
		cache.put(base, derived != null ? derived : FAILED);
		return derived;
	}

	// --- buffers --------------------------------------------------------------------------------

	private static long alignInfo(long offset) {
		long a = uniformAlign;
		return (offset + a - 1L) / a * a;
	}

	private static boolean ensureArena() {
		long version = ModelGeometryCache.contentVersion();
		if (arena != null && arenaVersion == version) {
			return true;
		}
		int bytes = ModelGeometryCache.arenaBytes();
		if (bytes <= 0) {
			return false;
		}
		if (arena != null) {
			InstanceBuffers.retireArena(arena);
		}
		ByteBuffer data = MemoryUtil.memByteBuffer(ModelGeometryCache.arenaAddress(), bytes);
		arena = RenderSystem.getDevice().createBuffer(() -> "Ephemera instanced model geometry",
			GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, data);
		arenaSlice = arena.slice();
		arenaVersion = version;
		return true;
	}

	// --- models ---------------------------------------------------------------------------------

	/** Uploads every batch of the cycle once, before its first draw. */
	private static boolean uploadModels(ModelInstancing.Cycle cycle) {
		if (cycle.uploaded) {
			return cycle.gpu != null;
		}
		cycle.uploaded = true;
		int batches = cycle.batchCount();
		long texels = 0L;
		long info = 0L;
		for (int i = 0; i < batches; i++) {
			ModelInstancing.Batch batch = cycle.batch(i);
			batch.texelBase = (int) texels;
			texels += batch.dataBytes() / InstanceRecordLayout.TEXEL_BYTES;
			batch.infoOffset = info;
			info += MODEL_INFO_BYTES;
			if (i + 1 < batches) info = alignInfo(info);
		}
		if (texels == 0L) {
			return false;
		}
		InstanceBuffers.pollRetiredArenas();
		if (!ensureArena()) {
			return false;
		}
		Slot slot = InstanceBuffers.acquire(texels * InstanceRecordLayout.TEXEL_BYTES, InstanceRecordLayout.TEXEL_BYTES, info);
		if (slot == null) {
			InstancingPolicy.disableModels("no instance buffer within the texel limit");
			return false;
		}
		try {
			try (Slot write = slot.write(slot.texels, texels * InstanceRecordLayout.TEXEL_BYTES)) {
				long dst = write.address;
				for (int i = 0; i < batches; i++) {
					ModelInstancing.Batch batch = cycle.batch(i);
					MemoryUtil.memCopy(batch.dataAddress(), dst + (long) batch.texelBase * InstanceRecordLayout.TEXEL_BYTES, batch.dataBytes());
				}
			}
			try (Slot write = slot.write(slot.info, info)) {
				long dst = write.address;
				for (int i = 0; i < batches; i++) {
					ModelInstancing.Batch batch = cycle.batch(i);
					long at = dst + batch.infoOffset;
					MemoryUtil.memPutInt(at, batch.texelBase);
					MemoryUtil.memPutInt(at + 4, batch.geometry().instanceTexels());
					MemoryUtil.memPutInt(at + 8, 0);
					MemoryUtil.memPutInt(at + 12, 0);
				}
			}
		} catch (Throwable t) {
			InstanceBuffers.releaseUnused(slot);
			throw t;
		}
		cycle.gpu = slot;
		return true;
	}

	/** {@code RenderTypeFeatureRenderer.executeGroup} TAIL: draws this group's instanced batches. */
	public static void drawModels(ModelInstancing.Cycle cycle, ModelInstancing.Plan plan, RenderPass pass, @Nullable OitStage stage) {
		try {
			if (!uploadModels(cycle)) {
				return;
			}
			Slot slot = (Slot) cycle.gpu;
			int maxIndices = 0;
			for (int i = 0; i < plan.size(); i++) {
				maxIndices = Math.max(maxIndices, plan.get(i).geometry().quadCount() * 6);
			}
			if (maxIndices == 0) {
				return;
			}
			RenderSystem.AutoStorageIndexBuffer indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
			GpuBuffer indexBuffer = indices.getBuffer(maxIndices);
			int instances = 0;
			pass.pushDebugGroup(MODEL_DEBUG_GROUP);
			try {
				RenderSystem.bindDefaultUniforms(pass);
				pass.setVertexBuffer(0, arenaSlice);
				pass.setIndexBuffer(indexBuffer, indices.type());
				pass.setUniform("EphemeraInstances", slot.texels);
				for (int i = 0; i < plan.size(); i++) {
					ModelInstancing.Batch batch = plan.get(i);
					drawModelBatch(batch, slot, pass, stage);
					instances += batch.instances();
				}
			} finally {
				pass.popDebugGroup();
			}
			InstancingPolicy.logModelDraw(backend, instances, plan.size());
		} catch (Throwable t) {
			InstancingPolicy.disableModels("instanced draw failed", t);
		}
	}

	/** Mirrors {@code PreparedRenderType.draw} with the instanced pipeline and geometry. */
	private static void drawModelBatch(ModelInstancing.Batch batch, Slot slot, RenderPass pass, @Nullable OitStage stage) {
		PreparedRenderType prepared = batch.prepared();
		RenderPipeline base;
		if (stage != null) {
			OitPipelineSet oit = prepared.oitPipelineSet();
			base = oit != null ? oit.getPipeline(stage) : null;
		} else {
			base = prepared.pipeline();
		}
		RenderPipeline pipeline = base != null ? instancedModelPipeline(base) : null;
		if (pipeline == null || batch.instances() == 0) {
			return;
		}
		ModelGeometry geometry = batch.geometry();
		int indexCount = geometry.quadCount() * 6;
		pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline));
		ScissorState scissor = prepared.scissorState();
		if (scissor.enabled()) {
			pass.enableScissor(scissor.x(), scissor.y(), scissor.width(), scissor.height());
		} else {
			pass.disableScissor();
		}
		pass.setUniform("DynamicTransforms", prepared.dynamicTransforms());
		List<PreparedRenderType.Texture> textures = prepared.textures();
		for (int i = 0, n = textures.size(); i < n; i++) {
			PreparedRenderType.Texture texture = textures.get(i);
			pass.setUniform(texture.name(), texture.textureView(), texture.sampler());
		}
		pass.setUniform("EphemeraInstanceInfo", slot.uniform(batch.infoOffset, MODEL_INFO_BYTES, uniformAlign));
		pass.drawIndexed(indexCount, batch.instances(), 0, geometry.baseVertex(), 0);
	}

	/** {@code finishExecute}: fences the cycle's upload and recycles its batches. */
	public static void finishModels(ModelInstancing.Cycle cycle) {
		InstanceBuffers.finish(cycle.gpu, false);
		cycle.gpu = null;
		cycle.finish();
	}

	// --- particles ------------------------------------------------------------------------------

	private static boolean uploadParticles() {
		if (ParticleGpuFrame.uploaded) {
			return ParticleGpuFrame.gpu != null;
		}
		ParticleGpuFrame.uploaded = true;
		int runs = ParticleGpuFrame.runCount();
		int visible = ParticleGpuFrame.visibleCount();
		if (runs == 0) {
			return false;
		}
		long info = 0L;
		for (int i = 0; i < runs; i++) {
			ParticleGpuFrame.Run run = ParticleGpuFrame.run(i);
			run.infoOffset = info;
			info += PARTICLE_INFO_BYTES;
			if (i + 1 < runs) info = alignInfo(info);
			ParticleGpuSnapshot snapshot = run.snapshot;
			if (snapshot != null && !uploadSnapshot(snapshot)) {
				return false;
			}
		}
		Slot slot = InstanceBuffers.acquire(Math.max(1, visible) * 4L, 4, info);
		if (slot == null) {
			InstancingPolicy.disableParticles("no particle index buffer within the texel limit");
			return false;
		}
		try {
			// Direct layers still bind a valid index view for the shared shader, but never read it.
			if (visible > 0) {
				try (Slot write = slot.write(slot.texels, (long) visible * Integer.BYTES)) {
					int[] indices = ParticleGpuFrame.visible();
					for (int i = 0; i < visible; i++) MemoryUtil.memPutInt(write.address + i * 4L, indices[i]);
				}
			}
			try (Slot write = slot.write(slot.info, info)) {
				long dst = write.address;
				for (int i = 0; i < runs; i++) {
					ParticleGpuFrame.Run run = ParticleGpuFrame.run(i);
					long at = dst + run.infoOffset;
					MemoryUtil.memPutFloat(at, run.offsetX);
					MemoryUtil.memPutFloat(at + 4, run.offsetY);
					MemoryUtil.memPutFloat(at + 8, run.offsetZ);
					MemoryUtil.memPutFloat(at + 12, run.partialTick);
					MemoryUtil.memPutFloat(at + 16, run.qx);
					MemoryUtil.memPutFloat(at + 20, run.qy);
					MemoryUtil.memPutFloat(at + 24, run.qz);
					MemoryUtil.memPutFloat(at + 28, run.qw);
					MemoryUtil.memPutInt(at + 32, run.start);
					MemoryUtil.memPutInt(at + 36, run.direct ? 1 : 0);
					MemoryUtil.memPutInt(at + 40, 0);
					MemoryUtil.memPutInt(at + 44, 0);
					MemoryUtil.memPutFloat(at + 48, run.forwardX);
					MemoryUtil.memPutFloat(at + 52, run.forwardY);
					MemoryUtil.memPutFloat(at + 56, run.forwardZ);
					MemoryUtil.memPutFloat(at + 60, run.farDepth);
				}
			}
		} catch (Throwable t) {
			InstanceBuffers.releaseUnused(slot);
			throw t;
		}
		ParticleGpuFrame.gpu = slot;
		return true;
	}

	/** Uploads a snapshot's records once per build into its own slot. */
	private static boolean uploadSnapshot(ParticleGpuSnapshot snapshot) {
		if (snapshot.gpu instanceof Slot current && snapshot.gpuVersion == snapshot.version()) {
			InstanceBuffers.markSnapshotUsed(current);
			return true;
		}
		releaseSnapshot(snapshot);
		long bytes = (long) snapshot.recordCount() * ParticleSnapshotLayout.RECORD_BYTES;
		if (bytes == 0L) {
			return false;
		}
		Slot slot = InstanceBuffers.acquire(bytes, InstanceRecordLayout.TEXEL_BYTES, 16L);
		if (slot == null) {
			InstancingPolicy.disableParticles("no particle record buffer within the texel limit");
			return false;
		}
		try (Slot write = slot.write(slot.texels, bytes)) {
			snapshot.uploadRecords(write.address);
		} catch (Throwable t) {
			InstanceBuffers.releaseUnused(slot);
			throw t;
		}
		snapshot.gpu = slot;
		snapshot.gpuVersion = snapshot.version();
		InstanceBuffers.markSnapshotUsed(slot);
		return true;
	}

	public static void releaseSnapshot(ParticleGpuSnapshot snapshot) {
		InstanceBuffers.releaseSnapshot(snapshot);
	}

	/**
	 * Replacement for {@code QuadParticleFeatureRenderer.drawLayers} when any submit of the group has
	 * snapshot runs. Draws each layer in vanilla order: per submit, its CPU quads (a sub-range of the
	 * layer's staged draw), then its GPU run. Returns {@code false} to let vanilla draw.
	 */
	public static boolean drawParticleLayers(StagedVertexBuffer staged, Map<SingleQuadParticle.Layer, StagedVertexBuffer.Draw> layers,
			Map<SingleQuadParticle.Layer, AbstractTexture> textures, RenderPass pass, @Nullable OitStage stage,
			List<QuadParticleFeatureRenderer.Submit> submits) {
		if (ParticleGpuFrame.runCount() == 0 || !anyRuns(submits)) {
			return false;
		}
		if (PARTICLE_LAYERS.busy) return false;
		PARTICLE_LAYERS.busy = true;
		boolean drew = false;
		try {
			if (!uploadParticles()) {
				return false;
			}
			Slot frameSlot = (Slot) ParticleGpuFrame.gpu;
			RenderSystem.AutoStorageIndexBuffer quads = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
			GpuBuffer quadIndexBuffer = quads.getBuffer(6);
			layers.forEach(PARTICLE_LAYERS);
			for (int i = 0; i < PARTICLE_LAYERS.size; i++) {
				SingleQuadParticle.Layer layer = PARTICLE_LAYERS.keys[i];
				StagedVertexBuffer.ExecuteInfo info = staged.getExecuteInfo(PARTICLE_LAYERS.draws[i]);
				AbstractTexture texture = textures.get(layer);
				RenderPipeline layerPipeline = particleBasePipeline(layer, stage);
				if (layerPipeline == null) {
					throw new IllegalStateException("No OIT pipeline for particle layer " + layer);
				}
				int quadCursor = 0;
				for (int s = 0, n = submits.size(); s < n; s++) {
					QuadParticleFeatureRenderer.Submit submit = submits.get(s);
					QuadParticleRenderState state = submit.particles();
					if (state.isEmpty() || layer.translucent() != submit.translucent() || !state.layers().contains(layer)) {
						continue;
					}
					int cpu = info == null ? 0 : Math.min(cpuQuads(state, layer), info.indexCount() / 6 - quadCursor);
					if (cpu > 0) {
						pass.setPipeline(RenderSystem.getCompiledPipeline(layerPipeline));
						pass.setVertexBuffer(0, info.vertexBuffer().slice());
						pass.setIndexBuffer(info.indexBuffer(), info.indexType());
						pass.setUniform("Sampler0", texture.getTextureView(), texture.getSampler());
						pass.drawIndexed(cpu * 6, 1, info.firstIndex() + quadCursor * 6, info.baseVertex(), 0);
						quadCursor += cpu;
						drew = true;
					}
					ParticleGpuFrame.Run run = state instanceof ParticleGpuRunHolder holder ? holder.ephemera$gpuRun(layer) : null;
					if (run != null && run.count > 0 && run.snapshot != null && run.snapshot.gpu instanceof Slot records) {
						RenderPipeline pipeline = instancedParticlePipeline(layerPipeline);
						if (pipeline == null) {
							continue;
						}
						pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline));
						pass.setUniform("Sampler0", texture.getTextureView(), texture.getSampler());
						// CPU layers in this same pass bind slot 0. The attribute-less pipeline has
						// no stride for that slot and the GL VAO code trusts every non-null slice.
						if (!"Vulkan".equals(backend)) pass.setVertexBuffer(0, null);
						pass.setIndexBuffer(quadIndexBuffer, quads.type());
						pass.setUniform("EphemeraParticleInfo", frameSlot.uniform(run.infoOffset, PARTICLE_INFO_BYTES, uniformAlign));
						pass.setUniform("EphemeraParticleRecords", records.texels);
						pass.setUniform("EphemeraParticleIndices", frameSlot.texels);
						pass.drawIndexed(6, run.count, 0, 0, 0);
						drew = true;
						InstancingPolicy.logParticleDraw(backend, run);
					}
				}
				if (info != null && quadCursor * 6 < info.indexCount()) {
					// Quads this reconstruction did not attribute to a submit: draw them as vanilla would.
					pass.setPipeline(RenderSystem.getCompiledPipeline(layerPipeline));
					pass.setVertexBuffer(0, info.vertexBuffer().slice());
					pass.setIndexBuffer(info.indexBuffer(), info.indexType());
					pass.setUniform("Sampler0", texture.getTextureView(), texture.getSampler());
					pass.drawIndexed(info.indexCount() - quadCursor * 6, 1, info.firstIndex() + quadCursor * 6, info.baseVertex(), 0);
					drew = true;
				}
			}
			return true;
		} catch (Throwable t) {
			// Later frames use the CPU path; this frame keeps whatever already drew.
			InstancingPolicy.disableParticles("instanced particle draw failed", t);
			return drew;
		} finally {
			PARTICLE_LAYERS.clear();
		}
	}

	// Render-thread scratch. IdentityHashMap.forEach walks its table in entry-set order
	// without allocating an iterator or entry wrappers. Nested draws use vanilla.
	private static final ParticleLayers PARTICLE_LAYERS = new ParticleLayers();

	private static final class ParticleLayers implements java.util.function.BiConsumer<SingleQuadParticle.Layer, StagedVertexBuffer.Draw> {
		private SingleQuadParticle.Layer[] keys = new SingleQuadParticle.Layer[8];
		private StagedVertexBuffer.Draw[] draws = new StagedVertexBuffer.Draw[8];
		private int size;
		private boolean busy;

		@Override
		public void accept(SingleQuadParticle.Layer layer, StagedVertexBuffer.Draw draw) {
			if (size == keys.length) {
				keys = java.util.Arrays.copyOf(keys, size * 2);
				draws = java.util.Arrays.copyOf(draws, size * 2);
			}
			keys[size] = layer;
			draws[size++] = draw;
		}

		void clear() {
			java.util.Arrays.fill(keys, 0, size, null);
			java.util.Arrays.fill(draws, 0, size, null);
			size = 0;
			busy = false;
		}
	}

	private static boolean anyRuns(List<QuadParticleFeatureRenderer.Submit> submits) {
		for (int i = 0, n = submits.size(); i < n; i++) {
			if (submits.get(i).particles() instanceof ParticleGpuRunHolder holder && holder.ephemera$hasGpuRuns()) {
				return true;
			}
		}
		return false;
	}

	private static int cpuQuads(QuadParticleRenderState state, SingleQuadParticle.Layer layer) {
		if (state instanceof QuadParticleStateDirectAccess direct
				&& direct.ephemera$storageForLayer(layer) instanceof QuadParticleStorageAccess storage) {
			return storage.ephemera$count();
		}
		return 0;
	}

	/** {@code QuadParticleFeatureRenderer.finishExecute}: fences this frame's particle buffers. */
	public static void finishParticles() {
		InstanceBuffers.finish(ParticleGpuFrame.gpu, true);
		ParticleGpuFrame.gpu = null;
		ParticleGpuFrame.uploaded = false;
	}

	static boolean supportsItemInstancing() {
		return false;
	}

	static boolean isMainTarget(RenderType renderType) {
		return false;
	}

	static boolean isItemRenderType(RenderType renderType) {
		return false;
	}

	static @Nullable RenderType standardItemGlintType() {
		return null;
	}

	/** Device teardown may bypass world unload and the normal per-frame retirement poll. */
	public static void closeVulkanDevice() {
		if (!"Vulkan".equals(backend)) return;
		ParticleGpuSnapshot.invalidateAll();
		InstanceBuffers.closeDevice();
		if (arena != null) arena.close();
		arena = null;
		arenaSlice = null;
		arenaVersion = 0L;
		maxTexels = 0;
		backend = "";
		MODEL_PIPELINES.clear();
		PARTICLE_PIPELINES.clear();
	}
}
