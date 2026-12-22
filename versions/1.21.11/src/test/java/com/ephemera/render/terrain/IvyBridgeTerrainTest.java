package com.ephemera.render.terrain;

import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.terrain.QuadBuckets;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.*;

class IvyBridgeTerrainTest {
	private static final String HD4000 = "Intel(R) HD Graphics 4000";

	@Test
	void requiresAnExplicitIntelModel() {
		assertTrue(IvyBridgeTerrain.matches(HD4000, "Intel"));
		assertTrue(IvyBridgeTerrain.matches("Mesa Intel(R) HD Graphics 2500 (IVB GT1)", "Intel Open Source Technology Center"));
		for (String renderer : new String[]{"Intel(R) HD Graphics", "Intel(R) HD Graphics 40000",
				"Intel(R) HD Graphics 4600", "Intel(R) UHD Graphics 630", "Intel(R) Arc(TM) A770 Graphics",
				"Intel(R) Iris(R) Xe Graphics", "Quadro RTX 4000", "AMD Radeon RX 9070 XT"}) {
			assertFalse(IvyBridgeTerrain.matches(renderer, "Intel"), renderer);
		}
		assertFalse(IvyBridgeTerrain.matches(HD4000, "NVIDIA Corporation"));
		assertFalse(IvyBridgeTerrain.matches(null, "Intel"));
		assertFalse(IvyBridgeTerrain.matches(HD4000, null));
	}

	@Test
	void onlyBoundsAutomaticBuildsOnSmallIvyBridgeSystems() {
		var config = new EphemeraConfig();
		assertEquals(2, IvyBridgeTerrain.configure(HD4000, "Intel", 4, 4, config));
		assertEquals(1, IvyBridgeTerrain.configure(HD4000, "Intel", 1, 4, config));
		assertEquals(8, IvyBridgeTerrain.configure(HD4000, "Intel", 8, 8, config));
		assertEquals(4, IvyBridgeTerrain.configure("Intel(R) UHD Graphics 630", "Intel", 4, 4, config));
		config.chunkBuilderThreads = 3;
		assertEquals(4, IvyBridgeTerrain.configure(HD4000, "Intel", 4, 4, config));
		config.chunkBuilderThreads = 0;
		config.terrainEngineEnabled = false;
		assertEquals(4, IvyBridgeTerrain.configure(HD4000, "Intel", 4, 4, config));
	}

	@Test
	void disjointCutoutRangesKeepUnassignedQuadsAndFitTheFallbackIndexBuffer() {
		var layout = QuadBuckets.of(new int[]{1, 1, 1, 1, 1, 1, 1}, new float[6]);
		var faces = new IvyBridgeTerrain(null, layout);
		int[] ranges = new int[QuadBuckets.MAX_VISIBLE_SPANS * 2];
		// East, south, unassigned, down. Storage order also contains hidden up, north and west.
		assertEquals(3, IvyBridgeTerrain.ranges(layout, 20, -20, 20, ranges));
		assertArrayEquals(new int[]{0, 6, 8, 12, 20, 6}, ranges);
		assertEquals(36, faces.indices(ChunkSectionLayer.CUTOUT, 42, 20, -20, 20));
		assertEquals(42, faces.indices(ChunkSectionLayer.SOLID, 42, 20, -20, 20));
	}

	@Test
	void groupsRealBlockVerticesAndKeepsTheCorrectSideOnBothDrawPaths() {
		var format = DefaultVertexFormat.BLOCK;
		int stride = format.getVertexSize();
		var state = new MeshData.DrawState(format, 8, 12, VertexFormat.Mode.QUADS, VertexFormat.IndexType.SHORT);
		try (var builder = new ByteBufferBuilder(8 * stride)) {
			builder.reserve(8 * stride);
			try (var mesh = new MeshData(builder.build(), state)) {
				ByteBuffer data = mesh.vertexBuffer();
				// West first, then east. The baker stores east before west.
				for (int v = 0; v < 8; v++) {
					int corner = v < 4 ? 3 - v : v - 4;
					data.putFloat(v * stride, v < 4 ? 0 : 16);
					data.putFloat(v * stride + 4, corner == 1 || corner == 2 ? 1 : 0);
					data.putFloat(v * stride + 8, corner >= 2 ? 1 : 0);
				}
				var result = new SectionCompiler.Results();
				result.renderedLayers.put(ChunkSectionLayer.TRANSLUCENT, mesh);
				assertNull(IvyBridgeTerrain.bake(result));
				result.renderedLayers.clear();
				result.renderedLayers.put(ChunkSectionLayer.SOLID, mesh);
				var faces = IvyBridgeTerrain.bake(result);
				assertNotNull(faces);
				assertEquals(16f, data.getFloat(0));
				assertEquals(0f, data.getFloat(4 * stride));
				int[] ranges = new int[QuadBuckets.MAX_VISIBLE_SPANS * 2];
				assertEquals(1, IvyBridgeTerrain.ranges(faces.solid(), -10, 0, 0, ranges));
				assertEquals(4, ranges[0]);
				assertEquals(6, ranges[1]);
				assertEquals((6L << 32) | 12, faces.indices(ChunkSectionLayer.SOLID, 12, -10, 0, 0));
				assertEquals(6, faces.indices(ChunkSectionLayer.SOLID, 12, 20, 0, 0));
				assertEquals(0, faces.indices(ChunkSectionLayer.SOLID, 12, 8, 0, 0));
				assertEquals(6, faces.indices(ChunkSectionLayer.SOLID, 12, 15.5, 0, 0));
				assertEquals(12, faces.indices(ChunkSectionLayer.TRANSLUCENT, 12, 8, 0, 0));
				assertEquals(18, faces.indices(ChunkSectionLayer.SOLID, 18, 8, 0, 0));
			}
		}
	}
}
