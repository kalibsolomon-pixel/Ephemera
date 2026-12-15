package com.ephemera.render.fastwrite;

import com.mojang.blaze3d.vertex.VertexConsumer;

public final class FastParticleQuadWriter {
	private FastParticleQuadWriter() {}

	public static boolean write(VertexConsumer consumer, float x, float y, float z, float qx, float qy,
			float qz, float qw, float size, float u0, float u1, float v0, float v1, int color, int light) {
		FastBufferState builder = FastVertexBuffer.access(consumer);
		FastVertexLayout layout = FastVertexBuffer.layout(builder);
		if (layout != FastVertexLayout.PARTICLE) {
			return false;
		}
		long address = FastVertexBuffer.reserve(builder, layout, 4);
		if (address == 0L) {
			return false;
		}
		int stride = layout.stride;
		writeQuad(address, stride, x, y, z, qx, qy, qz, qw, size, u0, u1, v0, v1, color, light);
		FastVertexBuffer.finish(builder, address + (long) stride * 3L, 4);
		return true;
	}

	/**
	 * Writes an entire {@code QuadParticleRenderState$Storage} layer in a single native buffer
	 * reservation, eliminating per-particle {@code FastVertexBuffer.access}/{@code reserve}/{@code finish}
	 * and lambda-dispatch overhead across 20,000+ particle frames.
	 */
	public static boolean writeBatch(VertexConsumer consumer, float[] floats, int[] ints, int count) {
		if (count <= 0) {
			return true;
		}
		if (count > (FastVertexBuffer.MAX_VERTICES >>> 2)) {
			return false;
		}
		FastBufferState builder = FastVertexBuffer.access(consumer);
		FastVertexLayout layout = FastVertexBuffer.layout(builder);
		if (layout != FastVertexLayout.PARTICLE) {
			return false;
		}
		int totalVertices = count << 2;
		long address = FastVertexBuffer.reserve(builder, layout, totalVertices);
		if (address == 0L) {
			return false;
		}
		int stride = layout.stride;
		int quadBytes = stride << 2;
		for (int p = 0, fi = 0, ii = 0; p < count; p++, fi += 12, ii += 2) {
			writeQuad(
				address,
				stride,
				floats[fi],
				floats[fi + 1],
				floats[fi + 2],
				floats[fi + 3],
				floats[fi + 4],
				floats[fi + 5],
				floats[fi + 6],
				floats[fi + 7],
				floats[fi + 8],
				floats[fi + 9],
				floats[fi + 10],
				floats[fi + 11],
				ints[ii],
				ints[ii + 1]
			);
			address += quadBytes;
		}
		FastVertexBuffer.finish(builder, address - stride, totalVertices);
		return true;
	}

	static void writeQuad(long address, int stride, float x, float y, float z, float qx, float qy,
			float qz, float qw, float size, float u0, float u1, float v0, float v1, int color, int light) {
		// Match Quaternionf.transform, including normalization of non-unit quaternions.
		// cornerZ is always 0, so only the X and Y rotated basis vectors (pre-scaled by size) are needed.
		float xx = qx * qx, yy = qy * qy, zz = qz * qz, ww = qw * qw;
		float xy = qx * qy, xz = qx * qz, yz = qy * qz;
		float xw = qx * qw, yw = qy * qw, zw = qz * qw;
		float s = size / (xx + yy + zz + ww);
		float s2 = 2.0f * s;
		float rx = (xx - yy - zz + ww) * s;
		float ry = (xy + zw) * s2;
		float rz = (xz - yw) * s2;
		float ux = (xy - zw) * s2;
		float uy = (yy - xx - zz + ww) * s;
		float uz = (yz + xw) * s2;

		int packedColor = FastVertexBuffer.packColor(color);
		int packedLight = FastVertexBuffer.packUv(light);

		// Corner 0: (+1, -1) -> (u1, v1)
		FastVertexBuffer.position(address, x + rx - ux, y + ry - uy, z + rz - uz);
		FastVertexBuffer.attributesParticle(address, u1, v1, packedColor, packedLight);
		address += stride;

		// Corner 1: (+1, +1) -> (u1, v0)
		FastVertexBuffer.position(address, x + rx + ux, y + ry + uy, z + rz + uz);
		FastVertexBuffer.attributesParticle(address, u1, v0, packedColor, packedLight);
		address += stride;

		// Corner 2: (-1, +1) -> (u0, v0)
		FastVertexBuffer.position(address, x - rx + ux, y - ry + uy, z - rz + uz);
		FastVertexBuffer.attributesParticle(address, u0, v0, packedColor, packedLight);
		address += stride;

		// Corner 3: (-1, -1) -> (u0, v1)
		FastVertexBuffer.position(address, x - rx - ux, y - ry - uy, z - rz - uz);
		FastVertexBuffer.attributesParticle(address, u0, v1, packedColor, packedLight);
	}
}
