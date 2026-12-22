package com.ephemera.render.terrain;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.instancing.PipelineAccess;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.shaders.UniformType;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Draws the solid and cutout terrain with a few multi-draw calls instead of one draw, one buffer and
 * one uniform per chunk section. Works on every device the game supports: the section of a vertex
 * comes from its number, which needs nothing newer than OpenGL 3.2.
 */
public final class ArenaTerrain {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/Terrain");
	private static final String PAGES = "EphemeraPages";
	private static final Identifier SHADER = Identifier.fromNamespaceAndPath("ephemera", "core/arena_terrain");
	/** Includes the vertex shader here repeats. The fragment shader stays the game's or the resource pack's. */
	private static final List<String> MIRRORED_SHADERS = List.of("core/terrain.vsh", "include/chunksection.glsl",
		"include/globals.glsl", "include/projection.glsl", "include/fog.glsl", "include/sample_lightmap.glsl");

	/** A section that is still fading in needs its own visibility. */
	private record Fading(SectionArena.Slot slot, boolean cutout, int info) {}

	private static final ArrayList<Fading> FADING = new ArrayList<>();
	private static @Nullable RenderPipeline solid, cutout;
	/** -1 undecided, 0 off, 1 on. Section builders read it from their threads. */
	private static volatile int state = -1;
	private static volatile boolean standardVertexShader;
	private static int maxIndices;
	private static boolean anything;

	private ArenaTerrain() {}

	/** Whether newly built sections go to an arena. Those already there are drawn either way. */
	public static boolean enabled() {
		return state > 0 || state < 0 && resolve();
	}

	/** For threads that cannot decide it. Until the render thread has, sections go the game's way. */
	public static boolean active() {
		return state > 0;
	}

	/** The game's vertex transform can be used for face culling even if the driver fails the multi-draw probe. */
	static boolean standardVertexShader() {
		return standardVertexShader;
	}

	private static boolean resolve() {
		state = 0;
		var config = EphemeraCommon.config();
		FabricLoader loader = FabricLoader.getInstance();
		for (String mod : new String[] {"sodium", "embeddium", "iris", "oculus", "vulkanmod", "canvas", "nvidium", "distanthorizons"}) {
			if (loader.isModLoaded(mod)) return false;
		}
		if (!config.terrainEngineEnabled || !config.terrainMultiDraw) return false;
		for (String path : MIRRORED_SHADERS) {
			for (Resource resource : Minecraft.getInstance().getResourceManager()
					.getResourceStack(Identifier.withDefaultNamespace("shaders/" + path))) {
				if (!"vanilla".equals(resource.sourcePackId())) {
					LOGGER.info("A resource pack replaces the terrain shaders; terrain multi-draw stands down");
					return false;
				}
			}
		}
		standardVertexShader = true;
		if (!VertexNumbering.includesBaseVertex()) {
			LOGGER.info("This driver numbers vertices its own way; terrain multi-draw stands down");
			return false;
		}
		if (readsSectionPosition()) {
			LOGGER.info("A resource pack's terrain shader uses the section position; terrain multi-draw stands down");
			return false;
		}
		solid = derive(ChunkSectionLayer.SOLID.pipeline());
		cutout = derive(ChunkSectionLayer.CUTOUT.pipeline());
		if (solid == null || cutout == null) {
			LOGGER.warn("The terrain multi-draw shader does not compile here; keeping the game's terrain drawing");
			return false;
		}
		state = 1;
		return true;
	}

	/** Visible sections share one uniform here, so a fragment shader cannot learn their position from it. */
	private static boolean readsSectionPosition() {
		Resource resource = Minecraft.getInstance().getResourceManager()
			.getResource(Identifier.withDefaultNamespace("shaders/core/terrain.fsh")).orElse(null);
		if (resource == null || "vanilla".equals(resource.sourcePackId())) return false;
		try (var reader = resource.openAsReader()) {
			return reader.lines().anyMatch(line -> line.contains("ChunkPosition"));
		} catch (IOException e) {
			return true;
		}
	}

	/** The section's opacity while it fades in. One that was uploaded after {@code now} was read counts as new. */
	public static float visibility(float visibility) {
		return visibility == Float.NEGATIVE_INFINITY ? 1f : Math.max(0f, visibility);
	}

	/** Resource reload: the game rebuilds all sections afterwards. */
	public static void onResourceReload() {
		standardVertexShader = false;
		state = -1;
	}

	private static @Nullable RenderPipeline derive(RenderPipeline base) {
		ShaderDefines.Builder defines = ShaderDefines.builder();
		base.getShaderDefines().values().forEach(defines::define);
		base.getShaderDefines().flags().forEach(defines::define);
		List<RenderPipeline.UniformDescription> uniforms = new ArrayList<>(base.getUniforms());
		uniforms.add(new RenderPipeline.UniformDescription(PAGES, UniformType.UNIFORM_BUFFER));
		RenderPipeline pipeline = PipelineAccess.derive(base, Identifier.fromNamespaceAndPath("ephemera", "arena/" + base.getLocation().getPath()),
			SHADER, defines.build(), uniforms, base.getVertexFormat());
		return RenderSystem.getDevice().precompilePipeline(pipeline).isValid() ? pipeline : null;
	}

	// --- one frame -------------------------------------------------------------------------------

	public static void begin() {
		SectionArena.releaseFreed();
		FADING.clear();
		maxIndices = 0;
		anything = false;
		ArrayList<SectionArena> arenas = SectionArena.all();
		for (int i = 0; i < arenas.size(); i++) {
			arenas.get(i).solid.size = 0;
			arenas.get(i).cutout.size = 0;
		}
	}

	/** Adds one layer of a visible section, nearest first. {@code info} is its uniform while it fades in, else -1. */
	public static void add(SectionArena.Slot slot, boolean cutoutLayer, int info) {
		if (info >= 0) {
			anything = true;
			maxIndices = Math.max(maxIndices, slot.indexCount);
			FADING.add(new Fading(slot, cutoutLayer, info));
		} else {
			addRange(slot, cutoutLayer, 0, slot.indexCount);
		}
	}

	/** Shift the base vertex so every range can use the same sequential indices starting at zero. */
	static void addRange(SectionArena.Slot slot, boolean cutoutLayer, int firstVertex, int indexCount) {
		anything = true;
		maxIndices = Math.max(maxIndices, indexCount);
		(cutoutLayer ? slot.arena.cutout : slot.arena.solid).add(indexCount, (slot.page << SectionArena.PAGE_SHIFT) + firstVertex);
	}

	/** {@code infos} holds the fading sections' uniforms; {@code whole} is one that is fully visible. */
	public static void draw(GpuTextureView atlas, GpuSampler sampler, GpuBufferSlice[] infos, GpuBufferSlice whole) {
		if (!anything) return;
		if (solid == null || cutout == null) return;
		ArrayList<SectionArena> arenas = SectionArena.all();
		for (int i = 0; i < arenas.size(); i++) arenas.get(i).uploadTable();
		RenderSystem.AutoStorageIndexBuffer sequence = RenderSystem.getSequentialBuffer(VertexFormat.Mode.QUADS);
		GpuBuffer indices = sequence.getBuffer(maxIndices);
		RenderTarget target = ChunkSectionLayerGroup.OPAQUE.outputTarget();
		try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(() -> "Ephemera terrain",
				target.getColorTextureView(), OptionalInt.empty(), target.getDepthTextureView(), OptionalDouble.empty())) {
			RenderSystem.bindDefaultUniforms(pass);
			TerrainAccess.bindTextures(pass, atlas, sampler);
			pass.setIndexBuffer(indices, sequence.type());
			for (int layer = 0; layer < 2; layer++) {
				boolean cut = layer == 1;
				pass.setPipeline(cut ? cutout : solid);
				pass.setUniform("ChunkSection", whole);
				for (int i = 0; i < arenas.size(); i++) {
					SectionArena arena = arenas.get(i);
					DrawList list = cut ? arena.cutout : arena.solid;
					if (list.size == 0) continue;
					pass.setUniform(PAGES, arena.table);
					pass.setVertexBuffer(0, arena.vertices);
					list.drawThrough(() -> pass.drawIndexed(0, 0, 6, 1));
				}
				for (int i = 0; i < FADING.size(); i++) {
					Fading fading = FADING.get(i);
					if (fading.cutout != cut) continue;
					SectionArena arena = fading.slot.arena;
					pass.setUniform("ChunkSection", infos[fading.info]);
					pass.setUniform(PAGES, arena.table);
					pass.setVertexBuffer(0, arena.vertices);
					pass.drawIndexed(fading.slot.page << SectionArena.PAGE_SHIFT, 0, fading.slot.indexCount, 1);
				}
			}
		}
	}
}
