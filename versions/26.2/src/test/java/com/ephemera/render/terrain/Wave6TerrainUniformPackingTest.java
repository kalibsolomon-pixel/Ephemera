package com.ephemera.render.terrain;

import net.minecraft.client.renderer.DynamicUniforms;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class Wave6TerrainUniformPackingTest {
	@Test
	void matchesVanillaUniformBytesAcrossReusedSlots() {
		int size = DynamicUniforms.CHUNK_SECTION_UBO_SIZE;
		assertEquals(size, RegionalChunkBatchPlan.SectionUniform.SIZE);
		Matrix4f modelView = new Matrix4f().rotateXYZ(0.25f, -0.5f, 0.75f).translate(1f, -2f, 3f);
		RegionalChunkBatchPlan.SectionUniform uniform = new RegionalChunkBatchPlan.SectionUniform(modelView);
		ByteBuffer expected = ByteBuffer.allocateDirect(3 * 256).order(ByteOrder.nativeOrder());
		ByteBuffer actual = ByteBuffer.allocateDirect(expected.capacity()).order(expected.order());
		for (int i = 0; i < expected.capacity(); i++) {
			expected.put(i, (byte) 0x5a);
			actual.put(i, (byte) 0x5a);
		}
		float[] visibility = {0.0f, -0.0f, 0.37f, 1.0f};
		for (int frame = 0; frame < visibility.length; frame++) {
			modelView.rotateY(0.1f * frame);
			int x = -256, y = frame * 16 - 128, z = 4096;
			int width = 2048 << (frame % 2), height = 1024;
			int offset = 256 * (frame % 3);
			new DynamicUniforms.ChunkSectionInfo(modelView, x, y, z, visibility[frame], width, height)
				.write(expected.position(offset));
			uniform.set(x, y, z, visibility[frame], width, height);
			uniform.write(actual.position(offset));
			assertEquals(offset + size, actual.position());
			assertEquals(expected.duplicate().clear(), actual.duplicate().clear());
		}
	}
}
