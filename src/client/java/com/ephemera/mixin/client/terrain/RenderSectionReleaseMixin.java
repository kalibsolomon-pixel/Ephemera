package com.ephemera.mixin.client.terrain;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;

/** A teleport can reset the entire section grid, including thousands of never-built slots. */
@Mixin(SectionRenderDispatcher.RenderSection.class)
abstract class RenderSectionReleaseMixin {
	@WrapMethod(method = "releaseSectionMesh")
	private void ephemera$releaseAllocatedMesh(SectionMesh mesh, Operation<Void> original) {
		// Only these shared sentinels are guaranteed to own no staged or uploaded buffers.
		// Keep the caller's cancellation, publication and locking, and always close the mesh.
		if (mesh == CompiledSectionMesh.UNCOMPILED || mesh == CompiledSectionMesh.EMPTY) {
			mesh.close();
			return;
		}
		original.call(mesh);
	}
}
