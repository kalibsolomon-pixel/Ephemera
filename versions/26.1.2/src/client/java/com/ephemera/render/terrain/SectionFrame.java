package com.ephemera.render.terrain;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexFormat;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.function.BiConsumer;
import net.minecraft.client.renderer.DynamicUniforms;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Util;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;

/** Collects what one frame draws of the visible sections. Render thread only. */
public final class SectionFrame {
	private static final ChunkSectionLayer[] LAYERS = ChunkSectionLayer.values();
	private static final ArrayList<BiConsumer<GpuBufferSlice[], RenderPass.UniformUploader>> UPLOADERS = new ArrayList<>();
	private static final ArrayList<DynamicUniforms.ChunkSectionInfo> INFOS = new ArrayList<>();
	private static @Nullable ChunkSectionsToRender current;
	private static @Nullable GpuBufferSlice whole;

	private SectionFrame() {}

	public static ChunkSectionsToRender prepare(@Nullable SectionRenderDispatcher dispatcher, List<RenderSection> visible,
			Matrix4fc modelView, GpuTextureView atlas) {
		EnumMap<ChunkSectionLayer, Int2ObjectOpenHashMap<List<RenderPass.Draw<GpuBufferSlice[]>>>> groups = new EnumMap<>(ChunkSectionLayer.class);
		for (ChunkSectionLayer layer : LAYERS) groups.put(layer, new Int2ObjectOpenHashMap<>());
		int maxIndices = 0;
		int width = atlas.getWidth(0), height = atlas.getHeight(0);
		// The uniforms are written before this returns, so all of them can share it.
		Matrix4f view = new Matrix4f(modelView);
		INFOS.clear();
		INFOS.add(new DynamicUniforms.ChunkSectionInfo(view, 0, 0, 0, 1f, width, height));
		ArenaTerrain.begin();
		ArenaTerrain.enabled();
		if (dispatcher != null) {
			dispatcher.lock();
			try {
				dispatcher.uploadGlobalGeomBuffersToGPU();
				ArenaUploads.of(dispatcher).upload();
				long now = Util.getMillis();
				for (int i = 0, size = visible.size(); i < size; i++) {
					RenderSection section = visible.get(i);
					SectionMesh mesh = section.getSectionMesh();
					if (mesh == CompiledSectionMesh.UNCOMPILED || mesh == CompiledSectionMesh.EMPTY) continue;
					SectionArena.Slot solid = null, cutout = null;
					boolean others = true;
					if (mesh instanceof ArenaSectionMesh arena) {
						solid = arena.ephemera$solid();
						cutout = arena.ephemera$cutout();
						others = arena.ephemera$hasOwnBuffers();
					}
					if (solid == null && cutout == null && !others) continue;
					float visibility = ArenaTerrain.visibility(section.getVisibility(now));
					int info = visibility < 1f ? info(section, view, visibility, width, height) : -1;
					if (solid != null) ArenaTerrain.add(solid, false, info);
					if (cutout != null) ArenaTerrain.add(cutout, true, info);
					if (!others) continue;
					for (ChunkSectionLayer layer : LAYERS) {
						if (layer == ChunkSectionLayer.SOLID && solid != null || layer == ChunkSectionLayer.CUTOUT && cutout != null) continue;
						SectionMesh.SectionDraw draw = mesh.getSectionDraw(layer);
						if (draw == null) continue;
						var slice = mesh instanceof ArenaUploads.Mesh own ? own.ephemera$slice(dispatcher, layer) : dispatcher.getRenderSectionSlice(mesh, layer);
						if (slice == null || draw.hasCustomIndexBuffer() && slice.indexBuffer() == null) continue;
						if (info < 0) info = info(section, view, visibility, width, height);
						GpuBuffer indices = null;
						VertexFormat.IndexType type = null;
						int firstIndex = 0;
						if (draw.hasCustomIndexBuffer()) {
							indices = slice.indexBuffer();
							type = draw.indexType();
							firstIndex = (int) (slice.indexBufferOffset() / type.bytes);
						} else {
							maxIndices = Math.max(maxIndices, draw.indexCount());
						}
						groups.get(layer).computeIfAbsent(0, key -> new ArrayList<>()).add(new RenderPass.Draw<>(0, slice.vertexBuffer(), indices,
							type, firstIndex, draw.indexCount(), (int) (slice.vertexBufferOffset() / layer.vertexFormat().getVertexSize()), uploader(info)));
					}
				}
			} finally {
				dispatcher.unlock();
			}
		}
		GpuBufferSlice[] infos = RenderSystem.getDynamicUniforms().writeChunkSections(INFOS.toArray(DynamicUniforms.ChunkSectionInfo[]::new));
		INFOS.clear();
		whole = infos[0];
		return current = new ChunkSectionsToRender(atlas, groups, maxIndices, infos);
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
		return sections.drawGroupsPerLayer().get(ChunkSectionLayer.SOLID).isEmpty()
			&& sections.drawGroupsPerLayer().get(ChunkSectionLayer.CUTOUT).isEmpty();
	}
}
