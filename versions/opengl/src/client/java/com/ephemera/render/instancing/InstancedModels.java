package com.ephemera.render.instancing;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.render.InstanceRecordLayout;
import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.render.terrain.VisibleSpriteTracker;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.shaders.UniformType;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.function.Consumer;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.client.renderer.SubmitNodeCollection;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.rendertype.LayeringTransform;
import net.minecraft.client.renderer.rendertype.OutputTarget;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.TextureTransform;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL31;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Draws entity and block entity models on the GPU: their boxes are uploaded once, and each frame only
 * sends where every part is.
 *
 * <p>An entity is drawn here with all of its layers or not at all. Layers that lie on each other, such
 * as armor, its trim and its glint, would flicker if two different calculations placed them. So one
 * layer that needs the game's own path (see-through skins, glowing outlines, block breaking, modded
 * models) keeps its whole entity there.
 *
 * <p>What is drawn here only writes opaque pixels, or glint on them. It can go first, in the order the
 * game drew it, and nothing after can tell. Render thread only.
 */
public final class InstancedModels {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/Instancing");
	private static final Identifier ENTITY_SHADER = Identifier.withDefaultNamespace("core/entity");
	private static final Identifier GLINT_SHADER = Identifier.withDefaultNamespace("core/glint");
	private static final Identifier INSTANCED_ENTITY = Identifier.fromNamespaceAndPath("ephemera", "core/instanced_entity");
	private static final Identifier INSTANCED_GLINT = Identifier.fromNamespaceAndPath("ephemera", "core/instanced_glint");
	private static final Identifier INSTANCED_ENTITY_RESOURCE = Identifier.fromNamespaceAndPath("ephemera", "shaders/core/instanced_entity.vsh");
	private static final Identifier INSTANCED_GLINT_RESOURCE = Identifier.fromNamespaceAndPath("ephemera", "shaders/core/instanced_glint.vsh");
	private static final List<String> MIRRORED_SHADERS = List.of("core/entity.vsh", "core/entity.fsh", "core/glint.vsh",
		"include/light.glsl", "include/fog.glsl", "include/dynamictransforms.glsl", "include/projection.glsl",
		"include/sample_lightmap.glsl", "include/globals.glsl");
	private static final VertexFormat GEOMETRY = VertexFormat.builder().add("Position", VertexFormatElement.POSITION)
		.add("UV0", VertexFormatElement.UV0).add("PartFace", VertexFormatElement.UV1).build();
	private static final String UNIFORM = "EphemeraInstances";
	private static final int TEXEL = InstanceRecordLayout.TEXEL_BYTES;
	/** A held item or an inventory screen is not worth a buffer. */
	private static final int MIN_SUBMITS = 4;
	private static final int CPU = 0, SURFACE = 1, BLENDED = 2, GLINT = 3;

	private static final class Type {
		final RenderSetup setup;
		int lastBatch = -1;
		int kind;
		@Nullable RenderPipeline pipeline;
		private long stamp = -1L;
		private boolean opaque;

		Type(RenderSetup setup) {
			this.setup = setup;
		}

		/** Looked up once per frame, because skins load late. */
		boolean opaqueTexels() {
			if (stamp != frame) {
				stamp = frame;
				RenderSetup.TextureBinding binding = setup.textures.get("Sampler0");
				AbstractTexture texture = binding == null || binding.sampler().get() != null ? null
					: Minecraft.getInstance().getTextureManager().getTexture(binding.location());
				// Filtering would blend cut-out edges into partial alpha.
				opaque = texture instanceof TextureOpacity known && known.ephemera$opaqueOrClear()
					&& texture.getSampler().getMinFilter() == FilterMode.NEAREST
					&& texture.getSampler().getMagFilter() == FilterMode.NEAREST;
			}
			return opaque;
		}
	}

	/** Every instance of one model with one render type, within one order. */
	private static final class Batch {
		Type type;
		ModelGeometry geometry;
		int previousOfType;
		GpuBufferSlice transform;
		Map<String, RenderSetup.TextureAndSampler> textures;
		int instances;
		long offset;
		final InstanceStaging data = new InstanceStaging();
	}

	private record Transform(LayeringTransform layering, TextureTransform texture, GpuBufferSlice slice) {}

	private static final IdentityHashMap<RenderType, Type> TYPES = new IdentityHashMap<>();
	private static final IdentityHashMap<RenderPipeline, RenderPipeline> PIPELINES = new IdentityHashMap<>();
	private static final LongOpenHashSet EXCLUDED = new LongOpenHashSet();
	private static final ArrayList<Batch> POOL = new ArrayList<>();
	private static final ArrayList<Transform> TRANSFORMS = new ArrayList<>();
	private static final float[] UV = new float[4];
	/** Records of this frame by place and model, so the glint copies its armor's pose. */
	private static final Long2IntOpenHashMap POSED = new Long2IntOpenHashMap();
	private static final ArrayList<SubmitNodeStorage.ModelSubmit<?>> POSED_SUBMITS = new ArrayList<>();
	private static final ArrayList<Batch> POSED_BATCHES = new ArrayList<>();
	private static final IntArrayList POSED_INDEX = new IntArrayList();
	private static final ClassValue<Boolean> VANILLA_MODEL = new ClassValue<>() {
		@Override
		protected Boolean computeValue(Class<?> type) {
			if (!type.getName().startsWith("net.minecraft.")) return false;
			for (Class<?> c = type; c != null && c != Model.class; c = c.getSuperclass()) {
				// Hooks that only move parts have run by the time the pose is read.
				if (ClientMixinIntrospection.hasForeignModelGeometryHooks(c)) return false;
			}
			return true;
		}
	};

	private static long frame;
	/** Batches in use: the first ones of the pool. */
	private static int used;
	private static int orderStart;
	/** The submits drawn here, by their position among all submits of the frame. */
	private static final BitSet TAKEN = new BitSet();
	private static int seen;
	private static int blockTexels;
	private static @Nullable MappableRingBuffer instances;
	private static @Nullable GpuBuffer arena;
	private static long arenaVersion;
	private static boolean failed;
	private static boolean logged;
	private static int allowed = -1;
	private static boolean overridesChecked, overridden;

	static {
		POSED.defaultReturnValue(-1);
	}

	private InstancedModels() {}

	/** Before the game draws the submitted models: draws those it can and takes them off the lists. */
	public static void draw(Collection<SubmitNodeCollection> orders) {
		// Even while nothing can be drawn here, for example with a pack that brings its own shaders.
		ModelGeometryCache.applyPendingClear();
		if (!enabled()) return;
		int submits = 0;
		counting: for (SubmitNodeCollection order : orders) {
			ModelFeatureRenderer.Storage storage = order.getModelSubmits();
			submits += storage.translucentModelSubmits.size();
			if (submits >= MIN_SUBMITS) break;
			for (List<?> list : PipelineAccess.solid(storage).values()) {
				submits += list.size();
				if (submits >= MIN_SUBMITS) break counting;
			}
		}
		if (submits < MIN_SUBMITS) return;
		frame++;
		try {
			for (SubmitNodeCollection order : orders) findExcluded(order.getModelSubmits());
			for (SubmitNodeCollection order : orders) {
				orderStart = used;
				capture(order.getModelSubmits());
			}
			if (used > 0) {
				drawBatches();
				// Only now: had anything failed, the game would still draw all of them itself.
				seen = 0;
				for (SubmitNodeCollection order : orders) removeTaken(order.getModelSubmits());
			}
		} catch (Throwable t) {
			failed = true;
			LOGGER.warn("GPU-instanced models disabled, using the CPU path", t);
		} finally {
			for (int i = 0; i < used; i++) {
				Batch batch = POOL.get(i);
				batch.type.lastBatch = -1;
				batch.type = null;
				batch.geometry = null;
				batch.transform = null;
				batch.textures = null;
				batch.instances = 0;
				batch.data.reset();
			}
			used = 0;
			seen = 0;
			TAKEN.clear();
			TRANSFORMS.clear();
			POSED.clear();
			POSED_SUBMITS.clear();
			POSED_BATCHES.clear();
			POSED_INDEX.clear();
			EXCLUDED.clear();
		}
	}

	/** Resource reload: textures, shaders and models may all be new. */
	public static void onResourceReload() {
		TYPES.clear();
		PIPELINES.clear();
		ModelGeometryCache.requestClear();
		overridesChecked = false;
		failed = false;
	}

	private static boolean enabled() {
		if (failed || !EphemeraCommon.config().entityGpuInstancing || !RenderSystem.isOnRenderThread()
				|| RenderSystem.outputColorTextureOverride != null || RenderSystem.outputDepthTextureOverride != null
				|| RenderSystem.getScissorStateForRenderTypeDraws().enabled()) {
			return false;
		}
		if (allowed < 0) {
			FabricLoader loader = FabricLoader.getInstance();
			boolean conflict = loader.isModLoaded("iris") || loader.isModLoaded("oculus") || loader.isModLoaded("vulkanmod")
				|| ClientMixinIntrospection.hasForeignMethodHooks(Model.class)
				|| ClientMixinIntrospection.hasForeignMethodHooks(ModelPart.class)
				|| ClientMixinIntrospection.hasForeignMethodHooks(ModelPart.Cube.class);
			allowed = conflict ? 0 : 1;
		}
		if (allowed == 0) return false;
		if (!overridesChecked) {
			overridesChecked = true;
			overridden = false;
			var resources = Minecraft.getInstance().getResourceManager();
			if (resources.getResource(INSTANCED_ENTITY_RESOURCE).isEmpty()
				|| resources.getResource(INSTANCED_GLINT_RESOURCE).isEmpty()) {
				overridden = true;
				LOGGER.info("Ephemera instanced shader resources are unavailable (install Fabric API to load mod assets on this version); GPU instancing stands down");
			} else {
				for (String path : MIRRORED_SHADERS) {
					for (Resource resource : resources
							.getResourceStack(Identifier.withDefaultNamespace("shaders/" + path))) {
						overridden |= !"vanilla".equals(resource.sourcePackId());
					}
				}
				if (overridden) LOGGER.info("Resource packs replace the entity shaders; GPU instancing stands down");
			}
		}
		return !overridden;
	}

	// --- which submits ---------------------------------------------------------------------------

	private static void findExcluded(ModelFeatureRenderer.Storage storage) {
		for (Map.Entry<RenderType, List<SubmitNodeStorage.ModelSubmit<?>>> entry : PipelineAccess.solid(storage).entrySet()) {
			List<SubmitNodeStorage.ModelSubmit<?>> list = entry.getValue();
			if (list.isEmpty()) continue;
			RenderType renderType = entry.getKey();
			Type type = type(renderType);
			for (int i = 0; i < list.size(); i++) {
				if (!drawable(list.get(i), renderType, type)) EXCLUDED.add(place(list.get(i)));
			}
		}
		List<SubmitNodeStorage.TranslucentModelSubmit<?>> list = storage.translucentModelSubmits;
		for (int i = 0; i < list.size(); i++) {
			SubmitNodeStorage.ModelSubmit<?> submit = list.get(i).modelSubmit();
			RenderType renderType = list.get(i).renderType();
			if (!drawable(submit, renderType, type(renderType))) EXCLUDED.add(place(submit));
		}
	}

	/** Where a submit is, exact to the bit: layers of one entity copy the same pose. */
	private static long place(SubmitNodeStorage.ModelSubmit<?> submit) {
		Matrix4f pose = submit.pose().pose();
		long h = Float.floatToRawIntBits(pose.m30()) * 0x9E3779B97F4A7C15L;
		h = (h ^ Float.floatToRawIntBits(pose.m31())) * 0x9E3779B97F4A7C15L;
		return (h ^ Float.floatToRawIntBits(pose.m32())) * 0x9E3779B97F4A7C15L;
	}

	private static boolean drawable(SubmitNodeStorage.ModelSubmit<?> submit, RenderType renderType, Type type) {
		if (type.kind == CPU || submit.crumblingOverlay() != null
				|| submit.outlineColor() != 0 && renderType.outline().isPresent()
				|| type.kind == BLENDED && (submit.tintedColor() >>> 24 != 255 || !type.opaqueTexels())) {
			return false;
		}
		Model<?> model = submit.model();
		if (!VANILLA_MODEL.get(model.getClass())) return false;
		ModelPart root = model.root();
		ModelGeometry geometry = ModelGeometryCache.geometry(root);
		if (geometry == null || geometry.instanceTexels() >= blockTexels()) return false;
		if (!geometry.validate(frame)) {
			ModelGeometryCache.invalidate(root);
			return false;
		}
		return true;
	}

	private static Type type(RenderType renderType) {
		Type type = TYPES.get(renderType);
		if (type == null) {
			type = new Type(renderType.state);
			type.kind = classify(renderType);
			if (type.kind != CPU) {
				type.pipeline = PIPELINES.computeIfAbsent(renderType.pipeline(), InstancedModels::derive);
				if (type.pipeline == null) type.kind = CPU;
			}
			TYPES.put(renderType, type);
		}
		return type;
	}

	private static int classify(RenderType renderType) {
		RenderPipeline pipeline = renderType.pipeline();
		if (renderType.isOutline() || renderType.mode() != VertexFormat.Mode.QUADS
				|| renderType.state.outputTarget != OutputTarget.MAIN_TARGET) {
			return CPU;
		}
		BlendFunction blend = PipelineAccess.blend(pipeline).orElse(null);
		boolean writesDepth = PipelineAccess.writesDepth(pipeline);
		if (GLINT_SHADER.equals(pipeline.getVertexShader())) {
			// It can only touch the surface under it.
			return pipeline.getVertexFormat() == DefaultVertexFormat.POSITION_TEX && PipelineAccess.depthEqual(pipeline)
				&& !writesDepth ? GLINT : CPU;
		}
		if (!ENTITY_SHADER.equals(pipeline.getVertexShader()) || !ENTITY_SHADER.equals(pipeline.getFragmentShader())
				|| pipeline.getVertexFormat() != PipelineAccess.ENTITY || pipeline.getShaderDefines().flags().contains("DISSOLVE")) {
			return CPU;
		}
		if (blend == null) return PipelineAccess.depthEqual(pipeline) || PipelineAccess.depthNearest(pipeline) && writesDepth ? SURFACE : CPU;
		return blend.equals(BlendFunction.TRANSLUCENT) && writesDepth && PipelineAccess.depthNearest(pipeline)
			&& pipeline.getShaderDefines().values().containsKey("ALPHA_CUTOUT") ? BLENDED : CPU;
	}

	/** The same pipeline with the instanced vertex shader, or null if it does not compile. */
	private static @Nullable RenderPipeline derive(RenderPipeline base) {
		ShaderDefines.Builder defines = ShaderDefines.builder();
		base.getShaderDefines().values().forEach(defines::define);
		base.getShaderDefines().flags().forEach(defines::define);
		defines.define("EPHEMERA_TEXELS", blockTexels());
		List<RenderPipeline.UniformDescription> uniforms = new ArrayList<>(base.getUniforms());
		uniforms.add(new RenderPipeline.UniformDescription(UNIFORM, UniformType.UNIFORM_BUFFER));
		boolean glint = GLINT_SHADER.equals(base.getVertexShader());
		Identifier location = Identifier.fromNamespaceAndPath("ephemera",
			"instanced/" + base.getLocation().getNamespace() + "/" + base.getLocation().getPath());
		RenderPipeline pipeline = PipelineAccess.derive(base, location, glint ? INSTANCED_GLINT : INSTANCED_ENTITY,
			base.getFragmentShader(), defines.build(), uniforms, GEOMETRY);
		if (RenderSystem.getDevice().precompilePipeline(pipeline).isValid()) return pipeline;
		LOGGER.warn("No instanced variant of {}; it keeps the CPU path", base.getLocation());
		return null;
	}

	/** Every OpenGL 3.3 device allows 1024, and nearly all allow 4096. */
	private static int blockTexels() {
		if (blockTexels == 0) {
			blockTexels = Math.clamp(GL11.glGetInteger(GL31.GL_MAX_UNIFORM_BLOCK_SIZE) / TEXEL, 1024, 4096);
		}
		return blockTexels;
	}

	// --- capture ---------------------------------------------------------------------------------

	private static void capture(ModelFeatureRenderer.Storage storage) {
		for (Map.Entry<RenderType, List<SubmitNodeStorage.ModelSubmit<?>>> entry : PipelineAccess.solid(storage).entrySet()) {
			List<SubmitNodeStorage.ModelSubmit<?>> list = entry.getValue();
			if (list.isEmpty()) continue;
			Type type = type(entry.getKey());
			for (int i = 0; i < list.size(); i++, seen++) {
				if (take(list.get(i), type)) TAKEN.set(seen);
			}
		}
		List<SubmitNodeStorage.TranslucentModelSubmit<?>> list = storage.translucentModelSubmits;
		for (int i = 0; i < list.size(); i++, seen++) {
			SubmitNodeStorage.TranslucentModelSubmit<?> submit = list.get(i);
			if (take(submit.modelSubmit(), type(submit.renderType()))) TAKEN.set(seen);
		}
	}

	private static void removeTaken(ModelFeatureRenderer.Storage storage) {
		for (List<SubmitNodeStorage.ModelSubmit<?>> list : PipelineAccess.solid(storage).values()) removeTaken(list);
		removeTaken(storage.translucentModelSubmits);
	}

	private static <T> void removeTaken(List<T> list) {
		int start = seen, size = list.size();
		seen += size;
		if (size == 0) return;
		int first = TAKEN.nextSetBit(start);
		if (first < 0 || first >= seen) return;
		int kept = first - start;
		if (kept == 0 && TAKEN.nextClearBit(start) >= seen) {
			list.clear();
			return;
		}
		for (int i = kept + 1; i < size; i++) {
			if (!TAKEN.get(start + i)) list.set(kept++, list.get(i));
		}
		list.subList(kept, size).clear();
	}

	private static <S> boolean take(SubmitNodeStorage.ModelSubmit<S> submit, Type type) {
		if (type.kind == CPU) return false;
		long place = place(submit);
		if (EXCLUDED.contains(place)) return false;
		Model<? super S> model = submit.model();
		ModelGeometry geometry = ModelGeometryCache.geometry(model.root());
		if (geometry == null) return false;
		TextureAtlasSprite sprite = submit.sprite();
		VisibleSpriteTracker.drawn(sprite);
		UV[0] = sprite == null ? 0f : sprite.getU0();
		UV[1] = sprite == null ? 1f : sprite.getU1() - sprite.getU0();
		UV[2] = sprite == null ? 0f : sprite.getV0();
		UV[3] = sprite == null ? 1f : sprite.getV1() - sprite.getV0();
		Batch batch = batch(type, geometry);
		int bytes = geometry.instanceTexels() * TEXEL;
		long address = batch.data.reserve(bytes);
		long key = place ^ System.identityHashCode(model);
		int posed = POSED.get(key);
		SubmitNodeStorage.ModelSubmit<?> base = posed < 0 ? null : POSED_SUBMITS.get(posed);
		if (base != null && base.model() == model && base.state() == submit.state() && base.pose().pose().equals(submit.pose().pose())) {
			MemoryUtil.memCopy(POSED_BATCHES.get(posed).data.address() + (long) POSED_INDEX.getInt(posed) * bytes, address, bytes);
			ModelPoseCapture.writeHeader(address, submit.tintedColor(), submit.lightCoords(), submit.overlayCoords(), UV);
		} else {
			model.setupAnim(submit.state());
			ModelPoseCapture.write(geometry, submit.pose(), address, submit.tintedColor(), submit.lightCoords(), submit.overlayCoords(), UV);
			POSED.put(key, POSED_SUBMITS.size());
			POSED_SUBMITS.add(submit);
			POSED_BATCHES.add(batch);
			POSED_INDEX.add(batch.instances);
		}
		batch.instances++;
		return true;
	}

	private static Batch batch(Type type, ModelGeometry geometry) {
		// Skins often have distinct render types. Search only this type's geometry,
		// without merging across submit orders or changing the first-seen draw order.
		for (int i = type.lastBatch; i >= orderStart; i = POOL.get(i).previousOfType) {
			Batch batch = POOL.get(i);
			if (batch.geometry == geometry) return batch;
		}
		if (used == POOL.size()) POOL.add(new Batch());
		Batch batch = POOL.get(used);
		batch.previousOfType = type.lastBatch;
		type.lastBatch = used++;
		batch.type = type;
		batch.geometry = geometry;
		return batch;
	}

	// --- drawing ---------------------------------------------------------------------------------

	private static void drawBatches() {
		GpuDevice device = RenderSystem.getDevice();
		int block = blockTexels() * TEXEL;
		int align = Math.max(TEXEL, device.getUniformOffsetAlignment());
		long size = 0L;
		int quads = 0;
		for (int i = 0; i < used; i++) {
			Batch batch = POOL.get(i);
			batch.offset = size;
			int stride = batch.geometry.instanceTexels() * TEXEL;
			for (int left = batch.instances; left > 0; left -= perDraw(batch)) {
				size = align(size + TEXEL + (long) Math.min(left, perDraw(batch)) * stride, align);
			}
			quads = Math.max(quads, batch.geometry.quadCount());
		}
		GpuBuffer buffer = upload(size, block, align);
		uploadArena(device);
		for (int i = 0; i < used; i++) {
			// The first use of a texture uploads it, which cannot happen inside a render pass.
			Batch batch = POOL.get(i);
			batch.textures = batch.type.setup.getTextures();
			batch.transform = transform(batch.type.setup);
		}
		RenderSystem.AutoStorageIndexBuffer sequence = RenderSystem.getSequentialBuffer(VertexFormat.Mode.QUADS);
		GpuBuffer indices = sequence.getBuffer(quads * 6);
		RenderTarget target = Minecraft.getInstance().getMainRenderTarget();
		int count = 0;
		try (RenderPass pass = device.createCommandEncoder().createRenderPass(() -> "Ephemera instanced models",
				target.getColorTextureView(), OptionalInt.empty(), target.useDepth ? target.getDepthTextureView() : null, OptionalDouble.empty())) {
			RenderPipeline pipeline = null;
			GpuBufferSlice transform = null;
			for (int i = 0; i < used; i++) {
				Batch batch = POOL.get(i);
				if (pipeline != batch.type.pipeline) {
					pipeline = batch.type.pipeline;
					pass.setPipeline(pipeline);
					transform = null;
				}
				if (i == 0) {
					RenderSystem.bindDefaultUniforms(pass);
					pass.setVertexBuffer(0, arena);
					pass.setIndexBuffer(indices, sequence.type());
				}
				if (transform != batch.transform) {
					transform = batch.transform;
					pass.setUniform("DynamicTransforms", transform);
				}
				batch.textures.forEach((name, texture) -> pass.bindTexture(name, texture.textureView(), texture.sampler()));
				int stride = batch.geometry.instanceTexels() * TEXEL;
				long offset = batch.offset;
				for (int left = batch.instances; left > 0; left -= perDraw(batch)) {
					int n = Math.min(left, perDraw(batch));
					pass.setUniform(UNIFORM, buffer.slice(offset, block));
					pass.drawIndexed(batch.geometry.baseVertex(), 0, batch.geometry.quadCount() * 6, n);
					offset = align(offset + TEXEL + (long) n * stride, align);
				}
				count += batch.instances;
			}
		}
		instances.rotate();
		if (!logged) {
			logged = true;
			LOGGER.info("GPU-instanced models active on {} ({} models in {} draws)", device.getBackendName(), count, used);
		}
	}

	private static int perDraw(Batch batch) {
		return (blockTexels - 1) / batch.geometry.instanceTexels();
	}

	private static long align(long offset, int align) {
		return (offset + align - 1L) / align * align;
	}

	private static GpuBuffer upload(long size, int block, int align) {
		// Every draw binds a full block, so the last one needs room behind it.
		if (instances == null || instances.size() < size + block) {
			if (instances != null) instances.close();
			instances = new MappableRingBuffer(() -> "Ephemera instances", GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_UNIFORM,
				Math.toIntExact(align(Math.max(size + size / 2, 256 * 1024) + block, align)));
		}
		GpuBuffer buffer = instances.currentBuffer();
		try (GpuBuffer.MappedView view = RenderSystem.getDevice().createCommandEncoder().mapBuffer(buffer.slice(0L, size), false, true)) {
			long base = MemoryUtil.memAddress(view.data());
			for (int i = 0; i < used; i++) {
				Batch batch = POOL.get(i);
				int texels = batch.geometry.instanceTexels();
				long from = batch.data.address();
				long to = base + batch.offset;
				for (int left = batch.instances; left > 0; left -= perDraw(batch)) {
					long bytes = (long) Math.min(left, perDraw(batch)) * texels * TEXEL;
					MemoryUtil.memPutInt(to, texels);
					MemoryUtil.memCopy(from, to + TEXEL, bytes);
					from += bytes;
					to = base + align(to - base + TEXEL + bytes, align);
				}
			}
		}
		return buffer;
	}

	private static void uploadArena(GpuDevice device) {
		long version = ModelGeometryCache.contentVersion();
		if (arena != null && arenaVersion == version) return;
		if (arena != null) arena.close();
		arena = device.createBuffer(() -> "Ephemera model geometry", GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST,
			MemoryUtil.memByteBuffer(ModelGeometryCache.arenaAddress(), ModelGeometryCache.arenaBytes()));
		arenaVersion = version;
	}

	/** Must be written before the render pass opens; later calls find it again. */
	private static GpuBufferSlice transform(RenderSetup setup) {
		for (int i = 0; i < TRANSFORMS.size(); i++) {
			Transform transform = TRANSFORMS.get(i);
			if (transform.layering == setup.layeringTransform && transform.texture == setup.textureTransform) return transform.slice;
		}
		Consumer<Matrix4fStack> modifier = setup.layeringTransform.getModifier();
		Matrix4fStack modelView = RenderSystem.getModelViewStack();
		if (modifier != null) {
			modelView.pushMatrix();
			modifier.accept(modelView);
		}
		GpuBufferSlice slice = RenderSystem.getDynamicUniforms().writeTransform(RenderSystem.getModelViewMatrix(),
			new Vector4f(1f, 1f, 1f, 1f), new Vector3f(), setup.textureTransform.getMatrix());
		if (modifier != null) modelView.popMatrix();
		TRANSFORMS.add(new Transform(setup.layeringTransform, setup.textureTransform, slice));
		return slice;
	}
}
