package com.ephemera.core.terrain;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.*;

final class Wave2TerrainPacingVertexBakerTest {
	@Test
	void offsetOnlyRebaseMatchesThePreviousCopyPathByteForByte() {
		assertOffsetOnlyRebase(ByteBuffer.allocate(80));
		assertOffsetOnlyRebase(ByteBuffer.allocateDirect(80));
	}

	private static void assertOffsetOnlyRebase(ByteBuffer storage) {
		int base = 3;
		int stride = 17;
		int vertices = 4;
		for (int i = 0; i < storage.capacity(); i++) {
			storage.put(i, (byte) (i * 31));
		}
		ByteBuffer nativeView = storage.duplicate().order(ByteOrder.nativeOrder());
		for (int i = 0; i < vertices; i++) {
			int offset = base + i * stride;
			nativeView.putFloat(offset, i + 0.125f);
			nativeView.putFloat(offset + 4, i - 0.625f);
			nativeView.putFloat(offset + 8, -0.0f);
		}
		byte[] expected = new byte[storage.capacity()];
		storage.get(0, expected);
		byte[] payload = new byte[vertices * stride];
		storage.get(base, payload);
		ByteBuffer scratch = ByteBuffer.wrap(payload).order(ByteOrder.nativeOrder());
		for (int offset = 0; offset < payload.length; offset += stride) {
			scratch.putFloat(offset, scratch.getFloat(offset) + 240.0f);
			scratch.putFloat(offset + 4, scratch.getFloat(offset + 4) - 32.0f);
			scratch.putFloat(offset + 8, scratch.getFloat(offset + 8) + 0.0f);
		}
		System.arraycopy(payload, 0, expected, base, payload.length);

		ByteOrder oppositeOrder = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN
			? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN;
		storage.order(oppositeOrder).position(base).limit(base + payload.length).mark();
		assertNull(new SectionVertexBaker().bake(storage, vertices, stride, 240f, -32f, 0f, false));
		assertEquals(base, storage.position());
		assertEquals(base + payload.length, storage.limit());
		assertSame(oppositeOrder, storage.order());
		assertEquals(base, storage.reset().position());
		byte[] actual = new byte[storage.capacity()];
		storage.duplicate().clear().get(0, actual);
		assertArrayEquals(expected, actual);
	}
}
