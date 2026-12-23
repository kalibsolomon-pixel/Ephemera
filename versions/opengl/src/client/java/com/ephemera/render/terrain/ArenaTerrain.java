package com.ephemera.render.terrain;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.terrain.QuadBuckets;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderTarget;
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
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.DynamicUniforms;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Draws the solid and cutout terrain with a few multi-draw calls instead of one draw, one buffer and
 * one uniform per chunk section. Needs nothing newer than OpenGL 3.2.
 */
public final class ArenaTerrain {
	private static final Logger LOGGER = LoggerFactory.getLogger("Ephemera/Terrain");
	/** With these replaced, a shader could want to know which section a vertex is in. */
	private static final List<String> VERTEX_SHADERS = List.of("core/terrain.vsh", "include/chunksection.glsl",
		"include/globals.glsl", "include/projection.glsl", "include/fog.glsl", "include/sample_lightmap.glsl");

	/** A section that is still fading in needs its own visibility. */
	private record Fading(SectionArena.Slot slot, boolean cutout, int info) {}

	private static final ArrayList<Fading> FADING = new ArrayList<>();
	private static final int[] SPANS = new int[2 * QuadBuckets.MAX_VISIBLE_SPANS];
	/** -1 undecided, 0 off, 1 on. Section builders read it from their threads. */
	private static volatile int state = -1;
	private static int maxIndices;
	private static boolean anything;

	// This frame.
	private static ArrayList<DynamicUniforms.ChunkSectionInfo> infos;
	private static Matrix4f view;
	private static int atlasWidth, atlasHeight;
	private static Vec3 camera;

	private ArenaTerrain() {}

	/** Whether newly built sections go to an arena. Those already there are drawn either way. */
	public static boolean enabled() {
		return state > 0 || state < 0 && resolve();
	}

	/** For threads that cannot decide it. Until the render thread has, sections go the game's way. */
	public static boolean active() {
		return state > 0;
	}

	private static boolean resolve() {
		state = 0;
		FaceGroups.enable(false);
		var config = EphemeraCommon.config();
		if (TerrainShaders.otherRenderer() || !config.terrainEngineEnabled || !config.terrainMultiDraw) return false;
		if (TerrainShaders.replaced(VERTEX_SHADERS)) {
			LOGGER.info("A resource pack replaces the terrain shaders; terrain multi-draw stands down");
			return false;
		}
		if (readsSectionPosition()) {
			LOGGER.info("A resource pack's terrain shader uses the section position; terrain multi-draw stands down");
			return false;
		}
		FaceGroups.configure();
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
		state = -1;
		TerrainShaders.onResourceReload();
	}

	// --- one frame -------------------------------------------------------------------------------

	/** The arenas add the uniforms they need to {@code infos}, which the caller uploads after {@link #end}. */
	public static void begin(ArrayList<DynamicUniforms.ChunkSectionInfo> infos, Matrix4f view, int atlasWidth, int atlasHeight) {
		SectionArena.releaseFreed();
		ArenaTerrain.infos = infos;
		ArenaTerrain.view = view;
		ArenaTerrain.atlasWidth = atlasWidth;
		ArenaTerrain.atlasHeight = atlasHeight;
		camera = TerrainAccess.camera();
		FADING.clear();
		maxIndices = 0;
		anything = false;
		ArrayList<SectionArena> arenas = SectionArena.all();
		for (int i = 0; i < arenas.size(); i++) {
			arenas.get(i).solid.size = 0;
			arenas.get(i).cutout.size = 0;
			arenas.get(i).info = -1;
		}
	}

	/** Adds one layer of a visible section, nearest first. */
	public static void add(SectionArena.Slot slot, boolean cutoutLayer, float visibility) {
		if (visibility < 1f) {
			anything = true;
			maxIndices = Math.max(maxIndices, slot.indexCount);
			FADING.add(new Fading(slot, cutoutLayer, info(slot.arena, visibility)));
			return;
		}
		DrawList list = cutoutLayer ? slot.arena.cutout : slot.arena.solid;
		int base = slot.page << SectionArena.PAGE_SHIFT;
		QuadBuckets faces = slot.faces;
		if (faces == null) {
			anything = true;
			maxIndices = Math.max(maxIndices, slot.indexCount);
			list.add(slot.indexCount, base);
			return;
		}
		int spans = faces.spans(faces.visibleMask(camera.x - slot.x, camera.y - slot.y, camera.z - slot.z, FaceGroups.MARGIN), SPANS);
		for (int i = 0; i < spans * 2; i += 2) {
			// All draws start at the first index, so the first vertex moves instead.
			int count = (SPANS[i + 1] - SPANS[i]) * 6;
			anything = true;
			maxIndices = Math.max(maxIndices, count);
			list.add(count, base + SPANS[i] * 4);
		}
	}

	public static void end() {
		ArrayList<SectionArena> arenas = SectionArena.all();
		for (int i = 0; i < arenas.size(); i++) {
			SectionArena arena = arenas.get(i);
			if (arena.solid.size + arena.cutout.size > 0) arena.info = info(arena, 1f);
		}
		infos = null;
	}

	private static int info(SectionArena arena, float visibility) {
		infos.add(new DynamicUniforms.ChunkSectionInfo(view, arena.blockX(), arena.blockY(), arena.blockZ(), visibility, atlasWidth, atlasHeight));
		return infos.size() - 1;
	}

	/** {@code infos} are the uploaded uniforms. */
	public static void draw(GpuTextureView atlas, GpuSampler sampler, GpuBufferSlice[] infos) {
		if (!anything) return;
		ArrayList<SectionArena> arenas = SectionArena.all();
		RenderSystem.AutoStorageIndexBuffer sequence = RenderSystem.getSequentialBuffer(VertexFormat.Mode.QUADS);
		GpuBuffer indices = sequence.getBuffer(maxIndices);
		var solid = TerrainShaders.of(ChunkSectionLayer.SOLID, sampler);
		var cutout = TerrainShaders.of(ChunkSectionLayer.CUTOUT, sampler);
		RenderTarget target = ChunkSectionLayerGroup.OPAQUE.outputTarget();
		try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(() -> "Ephemera terrain",
				target.getColorTextureView(), OptionalInt.empty(), target.getDepthTextureView(), OptionalDouble.empty())) {
			RenderSystem.bindDefaultUniforms(pass);
			TerrainAccess.bindTextures(pass, atlas, sampler);
			pass.setIndexBuffer(indices, sequence.type());
			for (int layer = 0; layer < 2; layer++) {
				boolean cut = layer == 1;
				pass.setPipeline(cut ? cutout : solid);
				for (int i = 0; i < arenas.size(); i++) {
					SectionArena arena = arenas.get(i);
					DrawList list = cut ? arena.cutout : arena.solid;
					if (list.size == 0) continue;
					pass.setUniform("ChunkSection", infos[arena.info]);
					pass.setVertexBuffer(0, arena.vertices);
					list.drawThrough(() -> pass.drawIndexed(0, 0, 6, 1));
				}
				for (int i = 0; i < FADING.size(); i++) {
					Fading fading = FADING.get(i);
					if (fading.cutout != cut) continue;
					pass.setUniform("ChunkSection", infos[fading.info]);
					pass.setVertexBuffer(0, fading.slot.arena.vertices);
					pass.drawIndexed(fading.slot.page << SectionArena.PAGE_SHIFT, 0, fading.slot.indexCount, 1);
				}
			}
		}
	}
}
