package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.ArenaUploads;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** A mesh is as old as the task that built it. */
@Mixin(targets = "net.minecraft.client.renderer.chunk.SectionRenderDispatcher$RenderSection$RebuildTask")
abstract class ArenaMeshOrderMixin {
	@ModifyExpressionValue(method = "doTask", at = @At(value = "NEW", target = "net/minecraft/client/renderer/chunk/CompiledSectionMesh"))
	private CompiledSectionMesh ephemera$order(CompiledSectionMesh mesh) {
		ArenaUploads.Ordered task = (ArenaUploads.Ordered) this;
		((ArenaUploads.Mesh) mesh).ephemera$order(task.ephemera$order(), task.ephemera$node());
		return mesh;
	}
}
