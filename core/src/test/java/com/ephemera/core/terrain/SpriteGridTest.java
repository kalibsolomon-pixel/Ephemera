package com.ephemera.core.terrain;

import static org.junit.jupiter.api.Assertions.*;

import com.ephemera.core.terrain.SpriteGrid.Area;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import org.junit.jupiter.api.Test;

class SpriteGridTest {
	private static final int STRIDE = 28, UV = 16;

	private static void quad(ByteBuffer out, float u0, float v0, float u1, float v1) {
		float[][] corners = {{u0, v0}, {u0, v1}, {u1, v1}, {u1, v0}};
		for (float[] corner : corners) {
			int at = out.position();
			out.putFloat(at + UV, corner[0]).putFloat(at + UV + 4, corner[1]);
			out.position(at + STRIDE);
		}
	}

	@Test
	void findsTheTexturesOfAMesh() {
		SpriteGrid grid = new SpriteGrid(256, 128, List.of(new Area(0, 0, 16, 16), new Area(16, 0, 32, 32), new Area(240, 112, 16, 16)));
		ByteBuffer mesh = ByteBuffer.allocateDirect(STRIDE * 4 * 3).order(ByteOrder.nativeOrder());
		quad(mesh, 16 / 256f, 0, 48 / 256f, 32 / 128f);
		quad(mesh, 48 / 256f, 0, 64 / 256f, 16 / 128f);
		quad(mesh, 240 / 256f, 112 / 128f, 1f, 1f);
		mesh.flip();
		int[] marks = new int[grid.count()];
		grid.mark(mesh, STRIDE, UV, marks, 7);
		assertArrayEquals(new int[] {0, 7, 7}, marks);
		assertEquals(-1, grid.at(-0.1f, 2f));
		assertEquals(-1, grid.at(Float.NaN, 5f));
	}

	@Test
	void handlesTexturesOfAnySize() {
		SpriteGrid grid = new SpriteGrid(64, 64, List.of(new Area(0, 0, 2, 2), new Area(2, 0, 2, 2), new Area(8, 8, 8, 8)));
		assertTrue(grid.shared(0) && grid.shared(1), "too close together to tell apart");
		assertFalse(grid.shared(2));
		assertEquals(2, grid.at(12 / 64f, 12 / 64f));
		assertEquals(0, new SpriteGrid(16, 16, List.of()).count());
	}

	@Test
	void readsFromTheBuffersPosition() {
		SpriteGrid grid = new SpriteGrid(32, 16, List.of(new Area(16, 0, 16, 16)));
		ByteBuffer mesh = ByteBuffer.allocateDirect(STRIDE * 8).order(ByteOrder.nativeOrder());
		quad(mesh, 0.5f, 0, 1, 1);
		quad(mesh, 0, 0, 0.5f, 1);
		mesh.position(STRIDE * 4);
		int[] marks = new int[1];
		grid.mark(mesh, STRIDE, UV, marks, 1);
		assertEquals(0, marks[0]);
	}
}
