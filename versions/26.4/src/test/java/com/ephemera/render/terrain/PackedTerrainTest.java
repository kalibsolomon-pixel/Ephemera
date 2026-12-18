package com.ephemera.render.terrain;

import com.ephemera.core.terrain.DirectionalFaceMask;
import com.ephemera.core.terrain.MeshletBaker;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.minecraft.client.renderer.DynamicGpuData;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PackedTerrainTest {
	@Test
	void layerInstancesMatchMinecraftIncludingBothTexelOffsets() {
		int stride = InstanceBufferRing.BYTES_PER_ENTRY;
		ByteBuffer expected = ByteBuffer.allocateDirect(stride * 2).order(ByteOrder.nativeOrder());
		ByteBuffer actual = ByteBuffer.allocateDirect(stride * 2).order(ByteOrder.nativeOrder());
		new DynamicGpuData.ChunkSectionInfo(-32, 80, 16, .25f, 51, 83).write(expected);
		expected.position(stride);
		new DynamicGpuData.ChunkSectionInfo(-32, 80, 16, .25f, 93, 135).write(expected);
		InstanceBufferRing.writeEntries(actual, new int[]{-32, -32}, new int[]{80, 80}, new int[]{16, 16},
			new float[]{.25f, .25f}, new int[]{51, 93}, new int[]{83, 135}, 2);
		assertEquals(expected.clear(), actual);
	}

	@Test
	void meshShaderReceivesSectionPositionTintLightAndUvInVertexOrder() {
		var source = ByteBuffer.allocate(32 + 128).order(ByteOrder.nativeOrder());
		source.putInt(0, 0x070716).putInt(4, 0x4080ffff).putInt(8, 0xffffff80).putInt(12, 0x40f0e010);
		source.putFloat(32, .5f).putFloat(44, .25f).putFloat(48, .75f);
		var baker = new MeshletBaker();
		baker.beginSection();
		new RegionVertexBaking().pack(source, 1, 0, null, baker);
		var mesh = baker.finishPooled(0, 0, 0);
		assertNotNull(mesh);
		try {
			assertEquals(1536, mesh.quadWords[0]);
			assertEquals(0xe0100000, mesh.quadWords[1]);
			assertEquals(0xff204080, mesh.quadWords[2]);
			assertEquals(0x60002000, mesh.quadWords[3]);
			assertEquals(0x40f00000, mesh.quadWords[5]);
			assertEquals(0xff4080ff, mesh.quadWords[6]);
		} finally {
			MeshletBaker.recycle(mesh);
		}
	}

	@Test
	void reorderOnlyFaceRecordsAndPreserveBakedIndices() {
		int face = ChunkSectionLayer.SOLID.vertexBufferFaceSize();
		int baked = ChunkSectionLayer.SOLID.vertexBufferBakedFaceSize();
		int base = 8;
		int table = base + face * 2;
		ByteBuffer data = ByteBuffer.allocate(table + 2 * baked).order(ByteOrder.nativeOrder()).position(base);
		for (int i = 0; i < 2; i++) {
			int record = base + i * face;
			data.putInt(record, 0x070707 + i * 15).putInt(record + 20, i);
			for (int j = 0; j < 4; j++) {
				int p = table + i * baked + j * baked / 4;
				data.putFloat(p + 4, (j == 1 || j == 2) ? i : 1 - i);
				data.putFloat(p + 8, j >= 2 ? 1 : 0);
			}
		}
		byte[] original = data.array().clone();
		var sorter = new RegionVertexBaking();
		var layout = sorter.sort(data, 2, face, baked);
		assertNotNull(layout);
		assertEquals(0, layout.start(DirectionalFaceMask.EAST));
		assertEquals(1, layout.start(DirectionalFaceMask.WEST));
		assertEquals(1, data.getInt(base + 20));
		assertEquals(0, data.getInt(base + face + 20));
		assertEquals(base, data.position());
		assertEquals(ByteBuffer.wrap(original).position(table), data.duplicate().position(table));
		data.putInt(base + face + 20, 2);
		byte[] invalid = data.array().clone();
		assertNull(sorter.sort(data, 2, face, baked));
		assertArrayEquals(invalid, data.array());
	}
}
