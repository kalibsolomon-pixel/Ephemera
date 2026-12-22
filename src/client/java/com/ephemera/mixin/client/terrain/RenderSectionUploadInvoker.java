package com.ephemera.mixin.client.terrain;

import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Vanilla's upload callbacks, which mark a layer uploaded and swap the mesh in once all are. */
@Mixin(SectionRenderDispatcher.RenderSection.class)
public interface RenderSectionUploadInvoker {
	@Invoker("vertexBufferUploadCallback")
	void ephemera$vertexBufferUploadCallback(CompiledSectionMesh mesh, ChunkSectionLayer layer);

	@Invoker("indexBufferUploadCallback")
	void ephemera$indexBufferUploadCallback(CompiledSectionMesh mesh, ChunkSectionLayer layer, boolean skipSwapCheck);
}
