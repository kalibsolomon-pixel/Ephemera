package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.BufferBuilderDirectFinishAccess;
import com.ephemera.render.backend.ByteBufferBuilderPoolAccess;
import com.ephemera.render.backend.StagedDrawDirectAppend;
import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Finishes a {@link BufferBuilder} directly into a {@code StagedVertexBuffer$Draw}, skipping the
 * transient {@code MeshData} and {@code MeshData$DrawState} records that
 * {@code StagedVertexBuffer.finishLastVertexBuilder()} immediately discards, and reusing pooled
 * {@code ByteBufferBuilder$Result} slices from {@link ByteBufferBuilderPoolAccess}.
 * Auto-derived from MC 26.2 to MC 26.3 ({@code PrimitiveTopology} package rename).
 */
@Mixin(BufferBuilder.class)
abstract class BufferBuilderDirectFinishMixin implements BufferBuilderDirectFinishAccess {
	@Shadow @Final private ByteBufferBuilder buffer;
	@Shadow @Final private PrimitiveTopology primitiveTopology;
	@Shadow private boolean building;
	@Shadow private long vertexPointer;
	@Shadow private int vertices;

	@Shadow private void ensureBuilding() { throw new AssertionError(); }
	@Shadow private void endLastVertex() { throw new AssertionError(); }

	@Override
	public void ephemera$finishIntoStagedDraw(StagedDrawDirectAppend draw) {
		this.ensureBuilding();
		this.endLastVertex();
		int verts = this.vertices;
		if (verts != 0) {
			ByteBufferBuilder.Result slice =
				((ByteBufferBuilderPoolAccess) (Object) this.buffer).ephemera$buildStagedResult();
			if (slice != null) {
				int idxCount = this.primitiveTopology.indexCount(verts);
				draw.ephemera$appendDirect(slice, slice.size(), verts, idxCount);
			}
		}
		this.building = false;
		this.vertexPointer = -1L;
	}
}
