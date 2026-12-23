package com.ephemera.render.terrain;

import com.ephemera.core.terrain.QuadBuckets;
import com.ephemera.core.terrain.SectionVertexBaker;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SectionArenaTest {
	@Test
	void storedPositionsStayExactWithinReach() {
		assertTrue(SectionArena.reaches(-3, 4, 100, SectionArena.REACH - 3, 4, 100 - SectionArena.REACH));
		assertFalse(SectionArena.reaches(0, 0, 0, SectionArena.REACH + 1, 0, 0));
		assertFalse(SectionArena.reaches(0, 0, 0, 0, 0, -SectionArena.REACH - 1));
		// The farthest block edges, on the grid models use and one step off it.
		float far = SectionArena.REACH * 16 + 17;
		assertTrue(far < 1024);
		ByteBuffer vertex = ByteBuffer.allocateDirect(4 * 32).order(ByteOrder.nativeOrder());
		vertex.putFloat(0, 16f).putFloat(4, 1 / 16f).putFloat(8, 15.999f);
		new SectionVertexBaker().bake(vertex, 4, 32, SectionArena.REACH << 4, -(SectionArena.REACH << 4), 0, false);
		assertEquals(SectionArena.REACH * 16 + 16, vertex.getFloat(0));
		assertEquals(1 / 16.0 - SectionArena.REACH * 16, vertex.getFloat(4), 0.0);
		assertEquals(15.999f, vertex.getFloat(8));
	}

	@Test
	void takesLayersUpToHalfAnArena() {
		int stride = DefaultVertexFormat.BLOCK.getVertexSize();
		assertFalse(SectionArena.fits(0, stride));
		assertTrue(SectionArena.fits(4 * stride, stride));
		assertTrue(SectionArena.fits(SectionArena.PAGES / 2 * SectionArena.PAGE_VERTICES * stride, stride));
		assertFalse(SectionArena.fits((SectionArena.PAGES / 2 * SectionArena.PAGE_VERTICES + 4) * stride, stride));
	}

	@Test
	void sortedFacesKeepTheSideTheCameraSees() {
		int stride = DefaultVertexFormat.BLOCK.getVertexSize();
		ByteBuffer data = ByteBuffer.allocateDirect(8 * stride).order(ByteOrder.nativeOrder());
		// A face that looks west at x = 0, then one that looks east at x = 16.
		for (int v = 0; v < 8; v++) {
			int corner = v < 4 ? 3 - v : v - 4;
			data.putFloat(v * stride, v < 4 ? 0 : 16);
			data.putFloat(v * stride + 4, corner == 1 || corner == 2 ? 1 : 0);
			data.putFloat(v * stride + 8, corner >= 2 ? 1 : 0);
		}
		FaceGroups.enable(true);
		try {
			assertNull(FaceGroups.sort(ChunkSectionLayer.TRANSLUCENT, DefaultVertexFormat.BLOCK, data.slice(0, 7 * stride).order(ByteOrder.nativeOrder())));
			QuadBuckets faces = FaceGroups.sort(ChunkSectionLayer.SOLID, DefaultVertexFormat.BLOCK, data);
			assertNotNull(faces);
			int[] spans = new int[2 * QuadBuckets.MAX_VISIBLE_SPANS];
			for (int side : new int[] {-10, 30}) {
				assertEquals(1, faces.spans(faces.visibleMask(side, 0, 0, FaceGroups.MARGIN), spans));
				assertEquals(1, spans[1] - spans[0]);
				assertEquals(side < 0 ? 0f : 16f, data.getFloat(spans[0] * 4 * stride));
			}
			assertEquals(0, faces.spans(faces.visibleMask(8, 0, 0, FaceGroups.MARGIN), spans));
		} finally {
			FaceGroups.enable(false);
		}
	}

	@Test
	void leavesVerticesAloneWithoutIntegratedGraphics() {
		FaceGroups.enable(false);
		assertNull(FaceGroups.sort(ChunkSectionLayer.SOLID, DefaultVertexFormat.BLOCK,
			ByteBuffer.allocateDirect(4 * DefaultVertexFormat.BLOCK.getVertexSize())));
	}
}
