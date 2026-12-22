package com.ephemera.mixin.client.fastwrite;

import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.render.fastwrite.MeshSortAccess;
import com.ephemera.render.terrain.FastVertexSorting;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.CompactVectorArray;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import com.mojang.blaze3d.vertex.VertexSorting;
import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryUtil;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Sorts a mesh that is drawn once and thrown away without the centre array, the order array and
 * the per-index callback of {@code MeshData.sortQuads}. The index bytes are the same.
 */
@Mixin(MeshData.class)
abstract class MeshSortMixin implements MeshSortAccess {
	@Unique private static int ephemera$sortGate = -1; // -1 = unknown, 1 = allowed, 0 = foreign mixins

	@Shadow @Final private ByteBufferBuilder.Result vertexBuffer;
	@Shadow private ByteBufferBuilder.Result indexBuffer;
	@Shadow @Final private MeshData.DrawState drawState;

	@Override
	public boolean ephemera$sortOnce(ByteBufferBuilder target, VertexSorting sorting) {
		if (!(sorting instanceof FastVertexSorting fast) || drawState.mode() != VertexFormat.Mode.QUADS || !ephemera$allowed()) {
			return false;
		}
		VertexFormat format = drawState.format();
		int vertices = drawState.vertexCount();
		int stride = format.getVertexSize();
		if (vertices < 4 || (stride & 3) != 0 || format.getOffset(VertexFormatElement.POSITION) != 0) return false;
		ByteBuffer data = vertexBuffer.byteBuffer();
		if (data.remaining() < (long) vertices * stride) return false;
		int quads = vertices / 4;
		float[] centres = FastVertexSorting.centroidScratch(quads);
		FastVertexSorting.decodeQuadCentroids(MemoryUtil.memAddress(data), vertices, stride, 0, centres, 0);
		int[] order = fast.sortToScratch(centres, quads);
		// Growing the target may move the vertex data, which is no longer read from here on.
		int bytes = drawState.indexType().bytes;
		long out = target.reserve(quads * 6 * bytes);
		if (bytes == 2) {
			for (int i = 0; i < quads; i++, out += 12L) {
				int v = order[i] * 4;
				int first = v & 0xFFFF;
				int third = v + 2 & 0xFFFF;
				MemoryUtil.memPutInt(out, first | (v + 1) << 16);
				MemoryUtil.memPutInt(out + 4L, third | third << 16);
				MemoryUtil.memPutInt(out + 8L, v + 3 & 0xFFFF | first << 16);
			}
		} else {
			for (int i = 0; i < quads; i++, out += 24L) {
				int v = order[i] * 4;
				MemoryUtil.memPutInt(out, v);
				MemoryUtil.memPutInt(out + 4L, v + 1);
				MemoryUtil.memPutInt(out + 8L, v + 2);
				MemoryUtil.memPutInt(out + 12L, v + 2);
				MemoryUtil.memPutInt(out + 16L, v + 3);
				MemoryUtil.memPutInt(out + 20L, v);
			}
		}
		indexBuffer = target.build();
		return true;
	}

	@Unique
	private static boolean ephemera$allowed() {
		if (ephemera$sortGate < 0) {
			ephemera$sortGate = java.nio.ByteOrder.nativeOrder() == java.nio.ByteOrder.LITTLE_ENDIAN
				&& !ClientMixinIntrospection.hasForeignMixins(MeshData.class)
				&& !ClientMixinIntrospection.hasForeignMixins(MeshData.SortState.class)
				&& !ClientMixinIntrospection.hasForeignMixins(CompactVectorArray.class)
				&& !ClientMixinIntrospection.hasForeignMixins(ByteBufferBuilder.class)
				&& !ClientMixinIntrospection.hasForeignMixins(ByteBufferBuilder.Result.class) ? 1 : 0;
		}
		return ephemera$sortGate == 1;
	}
}
