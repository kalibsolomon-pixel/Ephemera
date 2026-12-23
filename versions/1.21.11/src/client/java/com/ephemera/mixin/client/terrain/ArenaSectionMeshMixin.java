package com.ephemera.mixin.client.terrain;

import com.ephemera.core.terrain.QuadBuckets;
import com.ephemera.render.terrain.ArenaSectionMesh;
import com.ephemera.render.terrain.ArenaTerrain;
import com.ephemera.render.terrain.FaceGroups;
import com.ephemera.render.terrain.SectionArena;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.util.Map;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionBuffers;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.chunk.TranslucencyPointOfView;
import net.minecraft.core.SectionPos;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Uploads the solid and cutout layers of a section into shared memory instead of buffers of their own. */
@Mixin(CompiledSectionMesh.class)
abstract class ArenaSectionMeshMixin implements ArenaSectionMesh {
	@Shadow @Final private Map<ChunkSectionLayer, SectionBuffers> buffers;
	@Unique private SectionArena.@Nullable Slot ephemera$solid;
	@Unique private SectionArena.@Nullable Slot ephemera$cutout;
	/** Until the layer is uploaded. */
	@Unique private @Nullable QuadBuckets ephemera$solidFaces;
	@Unique private @Nullable QuadBuckets ephemera$cutoutFaces;

	/** Runs on the section builder. */
	@Inject(method = "<init>", at = @At("RETURN"))
	private void ephemera$sortFaces(TranslucencyPointOfView view, SectionCompiler.Results results, CallbackInfo ci) {
		this.ephemera$solidFaces = ephemera$sortFaces(results, ChunkSectionLayer.SOLID);
		this.ephemera$cutoutFaces = ephemera$sortFaces(results, ChunkSectionLayer.CUTOUT);
	}

	@Unique
	private static @Nullable QuadBuckets ephemera$sortFaces(SectionCompiler.Results results, ChunkSectionLayer layer) {
		MeshData mesh = results.renderedLayers.get(layer);
		if (mesh == null || mesh.indexBuffer() != null || mesh.drawState().mode() != VertexFormat.Mode.QUADS) return null;
		return FaceGroups.sort(layer, mesh.drawState().format(), mesh.vertexBuffer());
	}

	@Inject(method = "uploadMeshLayer", at = @At("HEAD"), cancellable = true)
	private void ephemera$store(ChunkSectionLayer layer, MeshData mesh, long section, CallbackInfo ci) {
		boolean solid = layer == ChunkSectionLayer.SOLID;
		if (!solid && layer != ChunkSectionLayer.CUTOUT) return;
		// Only the first upload is the mesh whose faces were sorted.
		QuadBuckets faces = solid ? this.ephemera$solidFaces : this.ephemera$cutoutFaces;
		if (solid) this.ephemera$solidFaces = null;
		else this.ephemera$cutoutFaces = null;
		if (this.buffers.containsKey(layer) || !ArenaTerrain.enabled()) return;
		MeshData.DrawState state = mesh.drawState();
		if (mesh.indexBuffer() != null || state.mode() != VertexFormat.Mode.QUADS
				|| state.format() != layer.pipeline().getVertexFormat()) return;
		SectionArena.Slot slot = SectionArena.store(mesh.vertexBuffer(), state.format().getVertexSize(), state.indexCount(),
			SectionPos.x(section), SectionPos.y(section), SectionPos.z(section), faces);
		if (slot == null) return;
		if (solid) {
			if (this.ephemera$solid != null) this.ephemera$solid.free();
			this.ephemera$solid = slot;
		} else {
			if (this.ephemera$cutout != null) this.ephemera$cutout.free();
			this.ephemera$cutout = slot;
		}
		ci.cancel();
	}

	@ModifyReturnValue(method = "hasRenderableLayers", at = @At("RETURN"))
	private boolean ephemera$hasLayers(boolean original) {
		return original || this.ephemera$solid != null || this.ephemera$cutout != null;
	}

	@ModifyReturnValue(method = "isEmpty", at = @At("RETURN"))
	private boolean ephemera$isEmpty(boolean original, ChunkSectionLayer layer) {
		return original && !(layer == ChunkSectionLayer.SOLID && this.ephemera$solid != null
			|| layer == ChunkSectionLayer.CUTOUT && this.ephemera$cutout != null);
	}

	@Inject(method = "close", at = @At("HEAD"))
	private void ephemera$free(CallbackInfo ci) {
		if (this.ephemera$solid != null) this.ephemera$solid.free();
		if (this.ephemera$cutout != null) this.ephemera$cutout.free();
		this.ephemera$solid = this.ephemera$cutout = null;
	}

	@Override
	public SectionArena.@Nullable Slot ephemera$solid() {
		return this.ephemera$solid;
	}

	@Override
	public SectionArena.@Nullable Slot ephemera$cutout() {
		return this.ephemera$cutout;
	}

	@Override
	public boolean ephemera$hasOwnBuffers() {
		return !this.buffers.isEmpty();
	}
}
