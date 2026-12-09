package com.ephemera.render.fastwrite;

import com.mojang.blaze3d.vertex.VertexConsumer;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

import static java.lang.Float.floatToRawIntBits;
import static org.joml.Math.fma;
import static org.lwjgl.system.MemoryUtil.memPutFloat;
import static org.lwjgl.system.MemoryUtil.memPutInt;

public final class FastGlyphWriter {
	/** Accessor implemented by {@code AuroraSdfCellMixin} on Aurora's {@code SdfAtlas$Cell}. */
	public interface SdfCell {
		float ephemera$u0();
		float ephemera$u1();
		float ephemera$v0();
		float ephemera$v1();
	}

	private FastGlyphWriter() {}

	public static boolean writeGlyph(VertexConsumer consumer, Matrix4fc matrix, boolean italic, boolean bold,
			float x, float y, float z, float left, float right, float up, float down,
			float u0, float u1, float v0, float v1, int color, int light) {
		float topShear = italic ? 1.0f - 0.25f * up : 0.0f;
		float bottomShear = italic ? 1.0f - 0.25f * down : 0.0f;
		float thickness = bold ? 0.1f : 0.0f;
		float minX = x + left;
		float maxX = x + right;
		float top = (y + up) - thickness;
		float bottom = (y + down) + thickness;
		return write(consumer, matrix, z,
			minX + topShear - thickness, top, minX + bottomShear - thickness, bottom,
			maxX + bottomShear + thickness, bottom, maxX + topShear + thickness, top,
			u0, u1, v0, v1, color, light);
	}

	public static boolean writeEffect(VertexConsumer consumer, Matrix4fc matrix, float offset, float depth,
			float x0, float y0, float x1, float y1, float u0, float u1, float v0, float v1, int color, int light) {
		float left = x0 + offset;
		float right = x1 + offset;
		float top = y0 + offset;
		float bottom = y1 + offset;
		return write(consumer, matrix, depth, left, bottom, right, bottom, right, top, left, top,
			u0, u1, v0, v1, color, light);
	}

	/**
	 * Single-reservation batched fast path for a full SDF glyph (1, 2, or 4 quads covering shadow + main + bold).
	 * Hoists buffer access, layout validation, matrix properties, and lightmap packing once per glyph.
	 */
	public static boolean writeSdfGlyph(VertexConsumer consumer, Matrix4fc matrix, int light,
			float penX, float penY, float quadLeft, float quadTop, float quadRight, float quadBottom,
			float boldOffset, float shadowOffset, int color, int shadowColor, boolean bold, boolean italic,
			float u0, float u1, float v0, float v1) {
		FastBufferState builder = FastVertexBuffer.access(consumer);
		FastVertexLayout layout = FastVertexBuffer.layout(builder);
		if ((layout != FastVertexLayout.COLOR_FIRST_TEXT && layout != FastVertexLayout.UI_TEXT
				&& layout != FastVertexLayout.WORLD_TEXT) || matrix == null) {
			return false;
		}
		boolean hasShadow = shadowColor != 0;
		int quadCount = (hasShadow ? 2 : 1) * (bold ? 2 : 1);
		int vertCount = quadCount << 2;
		long address = FastVertexBuffer.reserve(builder, layout, vertCount);
		if (address == 0L) {
			return false;
		}
		float topShift = italic ? (1.0f - 0.25f * quadTop) : 0.0f;
		float bottomShift = italic ? (1.0f - 0.25f * quadBottom) : 0.0f;
		int properties = matrix.properties();
		boolean identity = (properties & Matrix4fc.PROPERTY_IDENTITY) != 0;
		boolean translation = !identity && (properties & Matrix4fc.PROPERTY_TRANSLATION) != 0;
		float m00 = 0, m01 = 0, m02 = 0, m10 = 0, m11 = 0, m12 = 0, m30 = 0, m31 = 0, m32 = 0;
		if (!identity) {
			m30 = matrix.m30(); m31 = matrix.m31(); m32 = matrix.m32();
			if (!translation) {
				m00 = matrix.m00(); m01 = matrix.m01(); m02 = matrix.m02();
				m10 = matrix.m10(); m11 = matrix.m11(); m12 = matrix.m12();
			}
		}
		int stride = layout.stride;
		int packedLight = layout == FastVertexLayout.UI_TEXT ? 0 : FastVertexBuffer.packUv(light);
		long cursor = address;
		if (hasShadow) {
			int packedShadow = FastVertexBuffer.packColor(shadowColor);
			float sx = penX + shadowOffset;
			float sy = penY + shadowOffset;
			cursor = emitSdfQuad(cursor, stride, layout, identity, translation,
				m00, m01, m02, m10, m11, m12, m30, m31, m32,
				sx + quadLeft, sy + quadTop, sx + quadRight, sy + quadBottom,
				topShift, bottomShift, u0, u1, v0, v1, packedShadow, packedLight);
			if (bold) {
				float sbx = sx + boldOffset;
				cursor = emitSdfQuad(cursor, stride, layout, identity, translation,
					m00, m01, m02, m10, m11, m12, m30, m31, m32,
					sbx + quadLeft, sy + quadTop, sbx + quadRight, sy + quadBottom,
					topShift, bottomShift, u0, u1, v0, v1, packedShadow, packedLight);
			}
		}
		int packedColor = FastVertexBuffer.packColor(color);
		cursor = emitSdfQuad(cursor, stride, layout, identity, translation,
			m00, m01, m02, m10, m11, m12, m30, m31, m32,
			penX + quadLeft, penY + quadTop, penX + quadRight, penY + quadBottom,
			topShift, bottomShift, u0, u1, v0, v1, packedColor, packedLight);
		if (bold) {
			float bx = penX + boldOffset;
			cursor = emitSdfQuad(cursor, stride, layout, identity, translation,
				m00, m01, m02, m10, m11, m12, m30, m31, m32,
				bx + quadLeft, penY + quadTop, bx + quadRight, penY + quadBottom,
				topShift, bottomShift, u0, u1, v0, v1, packedColor, packedLight);
		}
		FastVertexBuffer.finish(builder, cursor - stride, vertCount);
		return true;
	}

	private static long emitSdfQuad(long address, int stride, FastVertexLayout layout,
			boolean identity, boolean translation,
			float m00, float m01, float m02, float m10, float m11, float m12, float m30, float m31, float m32,
			float x0, float y0, float x1, float y1, float topShift, float bottomShift,
			float u0, float u1, float v0, float v1, int packedColor, int packedLight) {
		float ax = x0 + topShift;
		float bx = x0 + bottomShift;
		float cx = x1 + bottomShift;
		float dx = x1 + topShift;
		long a1 = address + stride;
		long a2 = a1 + stride;
		long a3 = a2 + stride;
		if (identity) {
			FastVertexBuffer.position(address, ax, y0, 0.0f);
			FastVertexBuffer.position(a1, bx, y1, 0.0f);
			FastVertexBuffer.position(a2, cx, y1, 0.0f);
			FastVertexBuffer.position(a3, dx, y0, 0.0f);
		} else if (translation) {
			FastVertexBuffer.position(address, ax + m30, y0 + m31, m32);
			FastVertexBuffer.position(a1, bx + m30, y1 + m31, m32);
			FastVertexBuffer.position(a2, cx + m30, y1 + m31, m32);
			FastVertexBuffer.position(a3, dx + m30, y0 + m31, m32);
		} else {
			FastVertexBuffer.position(address, fma(m00, ax, fma(m10, y0, m30)), fma(m01, ax, fma(m11, y0, m31)), fma(m02, ax, fma(m12, y0, m32)));
			FastVertexBuffer.position(a1, fma(m00, bx, fma(m10, y1, m30)), fma(m01, bx, fma(m11, y1, m31)), fma(m02, bx, fma(m12, y1, m32)));
			FastVertexBuffer.position(a2, fma(m00, cx, fma(m10, y1, m30)), fma(m01, cx, fma(m11, y1, m31)), fma(m02, cx, fma(m12, y1, m32)));
			FastVertexBuffer.position(a3, fma(m00, dx, fma(m10, y0, m30)), fma(m01, dx, fma(m11, y0, m31)), fma(m02, dx, fma(m12, y0, m32)));
		}
		writeQuadAttributes(address, a1, a2, a3, layout, u0, u1, v0, v1, packedColor, packedLight);
		return a3 + stride;
	}

	private static boolean write(VertexConsumer consumer, Matrix4fc matrix, float z,
			float ax, float ay, float bx, float by, float cx, float cy, float dx, float dy,
			float u0, float u1, float v0, float v1, int color, int light) {
		FastBufferState builder = FastVertexBuffer.access(consumer);
		FastVertexLayout layout = FastVertexBuffer.layout(builder);
		if ((layout != FastVertexLayout.UI_TEXT && layout != FastVertexLayout.WORLD_TEXT
				&& layout != FastVertexLayout.COLOR_FIRST_TEXT) || matrix == null) {
			return false;
		}
		long address = FastVertexBuffer.reserve(builder, layout, 4);
		if (address == 0L) {
			return false;
		}
		int properties = matrix.properties();
		int packedColor = FastVertexBuffer.packColor(color);
		int stride = layout.stride;
		long a1 = address + stride;
		long a2 = a1 + stride;
		long a3 = a2 + stride;

		if ((properties & Matrix4fc.PROPERTY_IDENTITY) != 0) {
			FastVertexBuffer.position(address, ax, ay, z);
			FastVertexBuffer.position(a1, bx, by, z);
			FastVertexBuffer.position(a2, cx, cy, z);
			FastVertexBuffer.position(a3, dx, dy, z);
		} else if ((properties & Matrix4fc.PROPERTY_TRANSLATION) != 0) {
			float tx = matrix.m30(), ty = matrix.m31(), tz = matrix.m32() + z;
			FastVertexBuffer.position(address, ax + tx, ay + ty, tz);
			FastVertexBuffer.position(a1, bx + tx, by + ty, tz);
			FastVertexBuffer.position(a2, cx + tx, cy + ty, tz);
			FastVertexBuffer.position(a3, dx + tx, dy + ty, tz);
		} else {
			float m00 = matrix.m00(), m01 = matrix.m01(), m02 = matrix.m02();
			float m10 = matrix.m10(), m11 = matrix.m11(), m12 = matrix.m12();
			float tz0 = fma(matrix.m20(), z, matrix.m30());
			float tz1 = fma(matrix.m21(), z, matrix.m31());
			float tz2 = fma(matrix.m22(), z, matrix.m32());
			FastVertexBuffer.position(address, fma(m00, ax, fma(m10, ay, tz0)), fma(m01, ax, fma(m11, ay, tz1)), fma(m02, ax, fma(m12, ay, tz2)));
			FastVertexBuffer.position(a1, fma(m00, bx, fma(m10, by, tz0)), fma(m01, bx, fma(m11, by, tz1)), fma(m02, bx, fma(m12, by, tz2)));
			FastVertexBuffer.position(a2, fma(m00, cx, fma(m10, cy, tz0)), fma(m01, cx, fma(m11, cy, tz1)), fma(m02, cx, fma(m12, cy, tz2)));
			FastVertexBuffer.position(a3, fma(m00, dx, fma(m10, dy, tz0)), fma(m01, dx, fma(m11, dy, tz1)), fma(m02, dx, fma(m12, dy, tz2)));
		}

		int packedLight = layout.light >= 0 ? FastVertexBuffer.packUv(light) : 0;
		writeQuadAttributes(address, a1, a2, a3, layout, u0, u1, v0, v1, packedColor, packedLight);
		FastVertexBuffer.finish(builder, a3, 4);
		return true;
	}

	private static void writeQuadAttributes(long a0, long a1, long a2, long a3, FastVertexLayout layout,
			float u0, float u1, float v0, float v1, int packedColor, int packedLight) {
		int uv = layout.uv;
		if (FastVertexBuffer.LITTLE_ENDIAN) {
			long u0Bits = Integer.toUnsignedLong(floatToRawIntBits(u0));
			long u1Bits = Integer.toUnsignedLong(floatToRawIntBits(u1));
			long v0Bits = (long) floatToRawIntBits(v0) << 32;
			long v1Bits = (long) floatToRawIntBits(v1) << 32;
			FastVertexLayout.putLongUnaligned(a0 + uv, u0Bits | v0Bits);
			FastVertexLayout.putLongUnaligned(a1 + uv, u0Bits | v1Bits);
			FastVertexLayout.putLongUnaligned(a2 + uv, u1Bits | v1Bits);
			FastVertexLayout.putLongUnaligned(a3 + uv, u1Bits | v0Bits);
		} else {
			memPutFloat(a0 + uv, u0);
			memPutFloat(a0 + uv + 4, v0);
			memPutFloat(a1 + uv, u0);
			memPutFloat(a1 + uv + 4, v1);
			memPutFloat(a2 + uv, u1);
			memPutFloat(a2 + uv + 4, v1);
			memPutFloat(a3 + uv, u1);
			memPutFloat(a3 + uv + 4, v0);
		}
		int color = layout.color;
		memPutInt(a0 + color, packedColor);
		memPutInt(a1 + color, packedColor);
		memPutInt(a2 + color, packedColor);
		memPutInt(a3 + color, packedColor);
		int light = layout.light;
		if (light >= 0) {
			memPutInt(a0 + light, packedLight);
			memPutInt(a1 + light, packedLight);
			memPutInt(a2 + light, packedLight);
			memPutInt(a3 + light, packedLight);
		}
	}
}
