package com.ephemera.render.terrain;

import org.lwjgl.opengl.GL32C;
import org.lwjgl.system.MemoryUtil;

/** The arguments of one multi-draw call. All draws start at the first index. */
public final class DrawList {
	/** Set while a render pass draws an ordinary call that {@link #replace} turns into this list. */
	private static DrawList pending;

	private long counts, offsets, bases;
	private int capacity;
	int size;

	void add(int indexCount, int baseVertex) {
		if (size == capacity) grow();
		MemoryUtil.memPutInt(counts + size * 4L, indexCount);
		MemoryUtil.memPutInt(bases + size * 4L, baseVertex);
		size++;
	}

	private void grow() {
		int next = Math.max(256, capacity * 2);
		counts = MemoryUtil.nmemReallocChecked(counts, next * 4L);
		bases = MemoryUtil.nmemReallocChecked(bases, next * 4L);
		offsets = MemoryUtil.nmemReallocChecked(offsets, next * 8L);
		MemoryUtil.memSet(offsets, 0, next * 8L);
		capacity = next;
	}

	void close() {
		MemoryUtil.nmemFree(counts);
		MemoryUtil.nmemFree(bases);
		MemoryUtil.nmemFree(offsets);
		counts = bases = offsets = 0L;
		capacity = size = 0;
	}

	/** Runs one plain indexed draw through the game, which binds everything, and draws the list instead. */
	void drawThrough(Runnable plainDraw) {
		pending = this;
		try {
			plainDraw.run();
		} finally {
			pending = null;
		}
	}

	/** Called in place of the game's draw call. False when nothing is pending. */
	public static boolean replace(int mode, int indexType) {
		DrawList list = pending;
		if (list == null) return false;
		pending = null;
		GL32C.nglMultiDrawElementsBaseVertex(mode, list.counts, indexType, list.offsets, list.size, list.bases);
		return true;
	}
}
