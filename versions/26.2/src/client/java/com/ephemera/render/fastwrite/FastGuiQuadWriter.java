package com.ephemera.render.fastwrite;

import com.mojang.blaze3d.vertex.VertexConsumer;
import org.joml.Matrix3x2fc;

import static java.lang.Float.floatToRawIntBits;
import static org.lwjgl.system.MemoryUtil.memPutFloat;
import static org.lwjgl.system.MemoryUtil.memPutInt;

/**
 * Direct off-heap quad writers for 2D GUI primitives ({@code BlitRenderState} and
 * {@code ColoredRectangleRenderState}). Eliminates 4x {@code Vector2f} allocations in
 * {@code VertexConsumer.addVertexWith2DPose}, 16 virtual calls, and 4x {@code BufferBuilder.endLastVertex}
 * per GUI sprite, slot icon, button, or fill rectangle.
 */
public final class FastGuiQuadWriter {
	private FastGuiQuadWriter() {}

	public static boolean writeBlit(
		VertexConsumer consumer,
		Matrix3x2fc pose,
		int x0, int y0, int x1, int y1,
		float u0, float u1, float v0, float v1,
		int color
	) {
		FastBufferState builder = FastVertexBuffer.access(consumer);
		FastVertexLayout layout = FastVertexBuffer.layout(builder);
		if (layout != FastVertexLayout.UI_TEXT || pose == null) {
			return false;
		}
		long a0 = FastVertexBuffer.reserve(builder, layout, 4);
		if (a0 == 0L) {
			return false;
		}
		long a1 = a0 + 24L;
		long a2 = a0 + 48L;
		long a3 = a0 + 72L;
		write2DQuadPositions(a0, a1, a2, a3, pose, x0, y0, x1, y1);
		if (FastVertexBuffer.LITTLE_ENDIAN) {
			long u0Bits = Integer.toUnsignedLong(floatToRawIntBits(u0));
			long u1Bits = Integer.toUnsignedLong(floatToRawIntBits(u1));
			long v0Bits = (long) floatToRawIntBits(v0) << 32;
			long v1Bits = (long) floatToRawIntBits(v1) << 32;
			FastVertexLayout.putLongUnaligned(a0 + 12L, u0Bits | v0Bits);
			FastVertexLayout.putLongUnaligned(a1 + 12L, u0Bits | v1Bits);
			FastVertexLayout.putLongUnaligned(a2 + 12L, u1Bits | v1Bits);
			FastVertexLayout.putLongUnaligned(a3 + 12L, u1Bits | v0Bits);
		} else {
			memPutFloat(a0 + 12L, u0); memPutFloat(a0 + 16L, v0);
			memPutFloat(a1 + 12L, u0); memPutFloat(a1 + 16L, v1);
			memPutFloat(a2 + 12L, u1); memPutFloat(a2 + 16L, v1);
			memPutFloat(a3 + 12L, u1); memPutFloat(a3 + 16L, v0);
		}
		int packedColor = FastVertexBuffer.packColor(color);
		memPutInt(a0 + 20L, packedColor);
		memPutInt(a1 + 20L, packedColor);
		memPutInt(a2 + 20L, packedColor);
		memPutInt(a3 + 20L, packedColor);
		FastVertexBuffer.finish(builder, a3, 4);
		return true;
	}

	public static boolean writeColoredRect(
		VertexConsumer consumer,
		Matrix3x2fc pose,
		int x0, int y0, int x1, int y1,
		int col1, int col2
	) {
		FastBufferState builder = FastVertexBuffer.access(consumer);
		FastVertexLayout layout = FastVertexBuffer.layout(builder);
		if (layout != FastVertexLayout.UI_COLOR || pose == null) {
			return false;
		}
		long a0 = FastVertexBuffer.reserve(builder, layout, 4);
		if (a0 == 0L) {
			return false;
		}
		long a1 = a0 + 16L;
		long a2 = a0 + 32L;
		long a3 = a0 + 48L;
		write2DQuadPositions(a0, a1, a2, a3, pose, x0, y0, x1, y1);
		int p1 = FastVertexBuffer.packColor(col1);
		int p2 = col2 == col1 ? p1 : FastVertexBuffer.packColor(col2);
		memPutInt(a0 + 12L, p1);
		memPutInt(a1 + 12L, p2);
		memPutInt(a2 + 12L, p2);
		memPutInt(a3 + 12L, p1);
		FastVertexBuffer.finish(builder, a3, 4);
		return true;
	}

	private static void write2DQuadPositions(
		long a0, long a1, long a2, long a3,
		Matrix3x2fc pose, int x0, int y0, int x1, int y1
	) {
		float m00 = pose.m00();
		float m01 = pose.m01();
		float m10 = pose.m10();
		float m11 = pose.m11();
		float m20 = pose.m20();
		float m21 = pose.m21();
		if (m00 == 1.0f && m11 == 1.0f && m01 == 0.0f && m10 == 0.0f) {
			float fx0 = x0 + m20;
			float fy0 = y0 + m21;
			float fx1 = x1 + m20;
			float fy1 = y1 + m21;
			FastVertexBuffer.position(a0, fx0, fy0, 0.0f);
			FastVertexBuffer.position(a1, fx0, fy1, 0.0f);
			FastVertexBuffer.position(a2, fx1, fy1, 0.0f);
			FastVertexBuffer.position(a3, fx1, fy0, 0.0f);
			return;
		}
		float fx0 = (float) x0;
		float fy0 = (float) y0;
		float fx1 = (float) x1;
		float fy1 = (float) y1;
		if (m01 == 0.0f && m10 == 0.0f) {
			float px0 = m00 * fx0 + m20;
			float py0 = m11 * fy0 + m21;
			float px1 = m00 * fx1 + m20;
			float py1 = m11 * fy1 + m21;
			FastVertexBuffer.position(a0, px0, py0, 0.0f);
			FastVertexBuffer.position(a1, px0, py1, 0.0f);
			FastVertexBuffer.position(a2, px1, py1, 0.0f);
			FastVertexBuffer.position(a3, px1, py0, 0.0f);
			return;
		}
		FastVertexBuffer.position(a0, m00 * fx0 + (m10 * fy0 + m20), m01 * fx0 + (m11 * fy0 + m21), 0.0f);
		FastVertexBuffer.position(a1, m00 * fx0 + (m10 * fy1 + m20), m01 * fx0 + (m11 * fy1 + m21), 0.0f);
		FastVertexBuffer.position(a2, m00 * fx1 + (m10 * fy1 + m20), m01 * fx1 + (m11 * fy1 + m21), 0.0f);
		FastVertexBuffer.position(a3, m00 * fx1 + (m10 * fy0 + m20), m01 * fx1 + (m11 * fy0 + m21), 0.0f);
	}
}
