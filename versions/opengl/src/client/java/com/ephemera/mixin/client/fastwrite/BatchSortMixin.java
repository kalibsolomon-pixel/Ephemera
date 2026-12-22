package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.fastwrite.MeshSortAccess;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexSorting;
import net.minecraft.client.renderer.MultiBufferSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** The batch source ignores the sort state, so its translucent batches use the allocation-free sort. */
@Mixin(MultiBufferSource.BufferSource.class)
abstract class BatchSortMixin {
	@WrapOperation(
		method = "endBatch(Lnet/minecraft/client/renderer/rendertype/RenderType;Lcom/mojang/blaze3d/vertex/BufferBuilder;)V",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/MeshData;sortQuads(Lcom/mojang/blaze3d/vertex/ByteBufferBuilder;Lcom/mojang/blaze3d/vertex/VertexSorting;)Lcom/mojang/blaze3d/vertex/MeshData$SortState;")
	)
	private MeshData.SortState ephemera$sortOnce(MeshData mesh, ByteBufferBuilder target, VertexSorting sorting, Operation<MeshData.SortState> original) {
		if ((Object) mesh instanceof MeshSortAccess access && access.ephemera$sortOnce(target, sorting)) return null;
		return original.call(mesh, target, sorting);
	}
}
