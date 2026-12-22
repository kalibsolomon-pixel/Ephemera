package com.ephemera.render.fastwrite;

import com.mojang.blaze3d.vertex.VertexConsumer;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/** Finished vertices of text, written again somewhere else. */
public final class VertexCopy {
	private VertexCopy() {}

	/** Layout of the vertices {@code consumer} writes, if text in it can be copied. */
	public static @Nullable FastVertexLayout textLayout(VertexConsumer consumer) {
		FastBufferState builder = FastVertexBuffer.access(consumer);
		FastVertexLayout layout = builder == null ? null : FastVertexBuffer.layout(builder);
		return FastVertexBuffer.LITTLE_ENDIAN && layout != null && layout.color >= 0 && layout.light >= 0
			&& (layout == FastVertexLayout.WORLD_TEXT || layout == FastVertexLayout.COLOR_FIRST_TEXT) ? layout : null;
	}

	/** Appends {@code data}, vertices of {@code layout}, moved by {@code (x, y, z)}. */
	public static void append(VertexConsumer consumer, FastVertexLayout layout, int[] data, float x, float y, float z) {
		int words = layout.stride >> 2;
		int count = data.length / words;
		FastBufferState builder = FastVertexBuffer.access(consumer);
		long address = builder != null && FastVertexBuffer.layout(builder) == layout ? FastVertexBuffer.reserve(builder, layout, count) : 0L;
		if (address == 0L) {
			emit(consumer, layout, data, words, x, y, z);
			return;
		}
		long at = address;
		for (int i = 0; i < data.length; i += words) {
			MemoryUtil.memPutFloat(at, Float.intBitsToFloat(data[i]) + x);
			MemoryUtil.memPutFloat(at + 4, Float.intBitsToFloat(data[i + 1]) + y);
			MemoryUtil.memPutFloat(at + 8, Float.intBitsToFloat(data[i + 2]) + z);
			for (int j = 3; j < words; j++) MemoryUtil.memPutInt(at + 4L * j, data[i + j]);
			at += layout.stride;
		}
		FastVertexBuffer.finish(builder, at - layout.stride, count);
	}

	/** For a consumer another mod has wrapped. */
	private static void emit(VertexConsumer consumer, FastVertexLayout layout, int[] data, int words, float x, float y, float z) {
		for (int i = 0; i < data.length; i += words) {
			int color = data[i + (layout.color >> 2)];
			consumer.addVertex(Float.intBitsToFloat(data[i]) + x, Float.intBitsToFloat(data[i + 1]) + y, Float.intBitsToFloat(data[i + 2]) + z)
				.setColor(color & 0xFF00FF00 | color >>> 16 & 0xFF | (color & 0xFF) << 16)
				.setUv(Float.intBitsToFloat(data[i + (layout.uv >> 2)]), Float.intBitsToFloat(data[i + (layout.uv >> 2) + 1]))
				.setLight(data[i + (layout.light >> 2)]);
		}
	}
}
