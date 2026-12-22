package com.ephemera.render.terrain;

import com.ephemera.core.terrain.QuadBuckets;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.function.BiConsumer;
import net.minecraft.client.renderer.DynamicUniforms;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.chunk.SectionBuffers;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Util;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;

/** Collects what one frame draws of the visible sections. Render thread only. */
public final class SectionFrame {
	private static final ChunkSectionLayer[] LAYERS = ChunkSectionLayer.values();
	private static final int[] SPANS = new int[2 * QuadBuckets.MAX_VISIBLE_SPANS];
	private static final ArrayList<BiConsumer<GpuBufferSlice[], RenderPass.UniformUploader>> UPLOADERS = new ArrayList<>();
	private static final ArrayList<DynamicUniforms.ChunkSectionInfo> INFOS = new ArrayList<>();
	private static @Nullable ChunkSectionsToRender current;
	private static @Nullable GpuBufferSlice whole;

	private SectionFrame() {}

	public static ChunkSectionsToRender prepare(List<RenderSection> visible, Matrix4fc modelView,
			double x, double y, double z, GpuTextureView atlas) {
		EnumMap<ChunkSectionLayer, List<RenderPass.Draw<GpuBufferSlice[]>>> draws = new EnumMap<>(ChunkSectionLayer.class);
		for (ChunkSectionLayer layer : LAYERS) draws.put(layer, new ArrayList<>());
		int maxIndices = 0;
		int width = atlas.getWidth(0), height = atlas.getHeight(0);
		long now = Util.getMillis();
		// The uniforms are written before this returns, so all of them can share it.
		Matrix4f view = new Matrix4f(modelView);
		INFOS.clear();
		INFOS.add(new DynamicUniforms.ChunkSectionInfo(view, 0, 0, 0, 1f, width, height));
		ArenaTerrain.begin();
		boolean directional = IvyBridgeTerrain.enabled();
		for (int i = 0, size = visible.size(); i < size; i++) {
			RenderSection section = visible.get(i);
			SectionMesh mesh = section.getSectionMesh();
			SectionArena.Slot solid = null, cutout = null;
			if (mesh instanceof ArenaSectionMesh arena) {
				solid = arena.ephemera$solid();
				cutout = arena.ephemera$cutout();
				if (!arena.ephemera$hasOwnBuffers()) {
					if (solid == null && cutout == null) continue;
				}
			}
			float visibility = ArenaTerrain.visibility(section.getVisibility(now));
			IvyBridgeTerrain faces = directional && mesh instanceof IvyBridgeTerrain.Mesh m ? m.ephemera$faces() : null;
			double dx = 0, dy = 0, dz = 0;
			if (faces != null) {
				BlockPos origin = section.getRenderOrigin();
				dx = x - origin.getX();
				dy = y - origin.getY();
				dz = z - origin.getZ();
			}
			int info = -1;
			if (solid != null || cutout != null) {
				if (visibility < 1f) info = info(section, view, visibility, width, height);
				if (faces == null || info >= 0) {
					if (solid != null) ArenaTerrain.add(solid, false, info);
					if (cutout != null) ArenaTerrain.add(cutout, true, info);
				} else {
					if (solid != null) addVisible(solid, false, faces.solid(), dx, dy, dz);
					if (cutout != null) addVisible(cutout, true, faces.cutout(), dx, dy, dz);
				}
				if (!((ArenaSectionMesh) mesh).ephemera$hasOwnBuffers()) continue;
			}
			for (ChunkSectionLayer layer : LAYERS) {
				SectionBuffers buffers = mesh.getBuffers(layer);
				if (buffers == null) continue;
				boolean ownIndices = buffers.getIndexBuffer() != null;
				int first = 0, count = buffers.getIndexCount();
				if (faces != null && !ownIndices) {
					// Keep one draw per layer on drivers that failed the vertex numbering probe.
					long span = faces.indices(layer, count, dx, dy, dz);
					first = (int) (span >>> 32);
					count = (int) span - first;
					if (count == 0) continue;
				}
				if (info < 0) info = info(section, view, visibility, width, height);
				if (!ownIndices) maxIndices = Math.max(maxIndices, first + count);
				draws.get(layer).add(new RenderPass.Draw<>(0, buffers.getVertexBuffer(), buffers.getIndexBuffer(),
					ownIndices ? buffers.getIndexType() : null, first, count, uploader(info)));
			}
		}
		GpuBufferSlice[] infos = RenderSystem.getDynamicUniforms().writeChunkSections(INFOS.toArray(DynamicUniforms.ChunkSectionInfo[]::new));
		INFOS.clear();
		whole = infos[0];
		return current = new ChunkSectionsToRender(atlas, draws, maxIndices, infos);
	}

	private static void addVisible(SectionArena.Slot slot, boolean cutout, @Nullable QuadBuckets layout,
			double x, double y, double z) {
		if (layout == null || layout.quadCount() * 6 != slot.indexCount) {
			ArenaTerrain.add(slot, cutout, -1);
			return;
		}
		int spans = IvyBridgeTerrain.ranges(layout, x, y, z, SPANS);
		for (int i = 0; i < spans * 2; i += 2) {
			ArenaTerrain.addRange(slot, cutout, SPANS[i], SPANS[i + 1]);
		}
	}

	private static int info(RenderSection section, Matrix4f view, float visibility, int width, int height) {
		BlockPos origin = section.getRenderOrigin();
		INFOS.add(new DynamicUniforms.ChunkSectionInfo(view, origin.getX(), origin.getY(), origin.getZ(), visibility, width, height));
		return INFOS.size() - 1;
	}

	private static BiConsumer<GpuBufferSlice[], RenderPass.UniformUploader> uploader(int info) {
		while (UPLOADERS.size() <= info) {
			int index = UPLOADERS.size();
			UPLOADERS.add((infos, uploader) -> uploader.upload("ChunkSection", infos[index]));
		}
		return UPLOADERS.get(info);
	}

	/** Draws the arena part of the opaque layers. True when that was all of them. */
	public static boolean drawOpaque(ChunkSectionsToRender sections, GpuSampler sampler) {
		if (sections != current || whole == null) return false;
		ArenaTerrain.draw(sections.textureView(), sampler, sections.chunkSectionInfos(), whole);
		return sections.drawsPerLayer().get(ChunkSectionLayer.SOLID).isEmpty()
			&& sections.drawsPerLayer().get(ChunkSectionLayer.CUTOUT).isEmpty();
	}
}
