package com.ephemera.render.fastwrite;

import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import static org.junit.jupiter.api.Assertions.*;

class FastLinePairTest {
	@Test void duplicatesBothVerticesAndLeavesPendingVertexUntouched() {
		try (MemoryStack stack = MemoryStack.stackPush()) {
			long at = stack.ncalloc(8, 1, 56);
			MemoryUtil.memPutLong(at + 48, -1L);
			assertEquals(at + 48, FastLineWriter.putPair(at, -0f, -2f, 1.5f, 0x80abcdef, 0x81ff7f, 2049f));
			for (long vertex : new long[]{at, at + 24}) {
				assertEquals(-0f, MemoryUtil.memGetFloat(vertex));
				assertEquals(-2f, MemoryUtil.memGetFloat(vertex + 4));
				assertEquals(1.5f, MemoryUtil.memGetFloat(vertex + 8));
				assertEquals(0x80abcdef, MemoryUtil.memGetInt(vertex + 12));
				assertEquals(0x7f, MemoryUtil.memGetByte(vertex + 16) & 255);
				assertEquals(0xff, MemoryUtil.memGetByte(vertex + 17) & 255);
				assertEquals(0x81, MemoryUtil.memGetByte(vertex + 18) & 255);
				assertEquals(2049f, MemoryUtil.memGetFloat(vertex + 20));
			}
			assertEquals(-1L, MemoryUtil.memGetLong(at + 48));
		}
	}
}
