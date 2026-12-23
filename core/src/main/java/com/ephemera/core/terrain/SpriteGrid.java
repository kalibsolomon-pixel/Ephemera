package com.ephemera.core.terrain;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;

/**
 * Finds the animated textures that a mesh uses from its texture coordinates, so it does not matter which
 * code built the mesh. Never changes once made; any thread may ask.
 */
public final class SpriteGrid {
	/** Where a texture is in the atlas, in pixels. */
	public record Area(int x, int y, int width, int height) {}

	private final int columns, rows, count;
	private final short[] cells;
	private final boolean[] shared;

	public SpriteGrid(int width, int height, List<Area> sprites) {
		int cell = 16;
		for (Area area : sprites) {
			while (cell > 1 && ((area.x | area.y | area.width | area.height) & cell - 1) != 0) cell >>= 1;
		}
		cell = Math.max(cell, 4);
		count = sprites.size();
		columns = Math.max(1, width / cell);
		rows = Math.max(1, height / cell);
		cells = new short[columns * rows];
		shared = new boolean[count];
		Arrays.fill(cells, (short) -1);
		for (int id = 0; id < count; id++) {
			Area area = sprites.get(id);
			for (int y = area.y / cell; y <= Math.min(rows - 1, (area.y + area.height - 1) / cell); y++) {
				for (int x = area.x / cell; x <= Math.min(columns - 1, (area.x + area.width - 1) / cell); x++) {
					int before = cells[y * columns + x];
					if (before >= 0) shared[before] = shared[id] = true;
					cells[y * columns + x] = (short) id;
				}
			}
		}
	}

	public int count() {
		return count;
	}

	/** Textures too small to tell apart. They have to count as used all the time. */
	public boolean shared(int id) {
		return shared[id];
	}

	/** The animated texture at this place, or -1. */
	public int at(float u, float v) {
		int x = (int) (u * columns), y = (int) (v * rows);
		return x < 0 || y < 0 || x >= columns || y >= rows ? -1 : cells[y * columns + x];
	}

	/** Sets {@code marks} to {@code mark} for the textures of all quads. {@code uv} is where a vertex has its coordinates. */
	public void mark(ByteBuffer vertices, int stride, int uv, int[] marks, int mark) {
		int quad = stride * 4;
		for (int at = vertices.position() + uv, end = vertices.limit() - quad + uv; at <= end; at += quad) {
			// The middle, because corners lie on the border to the next texture.
			float u = vertices.getFloat(at) + vertices.getFloat(at + stride) + vertices.getFloat(at + 2 * stride) + vertices.getFloat(at + 3 * stride);
			float v = vertices.getFloat(at + 4) + vertices.getFloat(at + stride + 4) + vertices.getFloat(at + 2 * stride + 4) + vertices.getFloat(at + 3 * stride + 4);
			int id = at(u * 0.25f, v * 0.25f);
			if (id >= 0) marks[id] = mark;
		}
	}
}
