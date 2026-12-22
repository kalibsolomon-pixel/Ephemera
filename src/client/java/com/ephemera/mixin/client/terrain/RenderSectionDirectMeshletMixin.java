package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.DirectMeshletPolicy;
import com.ephemera.render.terrain.DirectMeshletUploads;
import com.ephemera.render.terrain.SectionLayout;
import com.ephemera.render.terrain.SectionMeshRenderCache;
import com.ephemera.core.terrain.BakedSectionMeshlets;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import java.nio.ByteBuffer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Keeps SOLID and CUTOUT layers that were baked into meshlets out of vanilla's vertex and index
 * buffers while the mesh-shader terrain path is active: their meshlets are uploaded instead, so
 * opaque terrain is staged and resident in VRAM once rather than twice.
 *
 * <p>This wraps the whole method, so {@code RenderSectionEmergencyFlushMixin}'s wrap of the inline
 * staging flush inside it only runs for layers that still take the vanilla path.
 */
@Mixin(SectionRenderDispatcher.RenderSection.class)
abstract class RenderSectionDirectMeshletMixin {
	@WrapMethod(method = "addSectionBuffersToUberBuffer")
	private boolean ephemera$meshletsOnly(ChunkSectionLayer layer, CompiledSectionMesh mesh, @Nullable ByteBuffer vertices,
										  @Nullable ByteBuffer indices, Operation<Boolean> original) {
		if (vertices != null && (layer == ChunkSectionLayer.SOLID || layer == ChunkSectionLayer.CUTOUT)
			&& DirectMeshletPolicy.active() && mesh.getSectionDraw(layer) != null
			&& mesh instanceof SectionMeshRenderCache cache && hasMeshlets(cache, layer)) {
			cache.ephemera$addMeshOnlyLayers(1 << layer.ordinal());
			DirectMeshletUploads.offer((SectionRenderDispatcher.RenderSection) (Object) this, mesh, layer,
				DirectMeshletPolicy.epoch());
			return true;
		}
		return original.call(layer, mesh, vertices, indices);
	}

	@Unique
	private static boolean hasMeshlets(SectionMeshRenderCache cache, ChunkSectionLayer layer) {
		SectionLayout layout = cache.ephemera$layout();
		BakedSectionMeshlets meshlets = layout != null ? layout.peekCpuMeshlets() : null;
		return meshlets != null && meshlets.hasLayer(layer.ordinal());
	}
}
