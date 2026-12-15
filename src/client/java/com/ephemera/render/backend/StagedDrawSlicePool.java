package com.ephemera.render.backend;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import java.util.ArrayList;

/**
 * Render-thread-only pool for {@code StagedVertexBuffer$Draw.vertexBufferSlices} lists.
 * Eliminates the #1 {@code ArrayList.grow} allocation hotspot across both Vulkan and OpenGL
 * without pooling the escaping {@code Draw} identity itself.
 */
public final class StagedDrawSlicePool {
	private static final int MAX_POOL = 256;
	private static final int INITIAL_CAPACITY = 16;
	private static final int MAX_RETAINED_LIST_SIZE = 1024;

	@SuppressWarnings("unchecked")
	private static final ArrayList<ByteBufferBuilder.Result>[] POOL = new ArrayList[MAX_POOL];
	private static int count;

	private StagedDrawSlicePool() {}

	public interface ReleasableDraw {
		void ephemera$releaseSliceList();
	}

	public static ArrayList<ByteBufferBuilder.Result> acquire() {
		if (count > 0) {
			ArrayList<ByteBufferBuilder.Result> list = POOL[--count];
			POOL[count] = null;
			return list;
		}
		return new ArrayList<>(INITIAL_CAPACITY);
	}

	public static void release(ArrayList<ByteBufferBuilder.Result> list) {
		if (list == null) {
			return;
		}
		boolean retain = list.size() <= MAX_RETAINED_LIST_SIZE && count < MAX_POOL;
		list.clear();
		if (retain) {
			POOL[count++] = list;
		}
	}
}
