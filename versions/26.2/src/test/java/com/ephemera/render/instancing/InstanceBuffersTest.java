package com.ephemera.render.instancing;

import com.ephemera.render.backend.GlWriteLease;
import com.ephemera.render.backend.VulkanPersistentWriteAccess;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;
import static org.junit.jupiter.api.Assertions.*;

final class InstanceBuffersTest {
	private static class Buffer extends GpuBuffer {
		final ByteBuffer memory = ByteBuffer.allocateDirect(4096);
		int closes;
		long mapped;
		Buffer() { super(USAGE_MAP_WRITE, 4096); }
		@Override public boolean isClosed() { return false; }
		@Override public void close() {}
		@Override public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
			assertFalse(read);
			assertTrue(write);
			assertEquals(0L, offset);
			mapped = length;
			return new GpuBufferSlice.MappedView(slice(offset, length), memory, () -> closes++);
		}
	}

	@Test
	void explicitLeaseAndFallbackWriteExactlyTheUsedPrefix() {
		class Gl extends Buffer implements GlWriteLease {
			long prefix;
			final GpuBufferSlice.MappedView lease = new GpuBufferSlice.MappedView(slice(), memory, () -> closes++);
			@Override public GpuBufferSlice.MappedView ephemera$tryWrite(long offset, long length) { return fail(); }
			@Override public GpuBufferSlice.MappedView ephemera$writePrefix(long used, long capacity) {
				assertEquals(size(), capacity);
				prefix = used;
				return lease;
			}
		}
		var slot = new InstanceBuffers.Slot();
		var gl = new Gl();
		var fallback = new Buffer();
		for (int size : new int[]{19, 42, 8, 4096}) {
			try (var write = slot.write(gl, size)) {
				assertEquals(MemoryUtil.memAddress(gl.memory), write.address);
			}
			assertEquals(size, gl.prefix);
			assertEquals(0, gl.mapped);
			try (var write = slot.write(fallback, size)) {
				assertEquals(size, fallback.mapped);
			}
		}
		assertEquals(4, gl.closes);
		assertEquals(4, fallback.closes);
		assertThrows(IllegalArgumentException.class, () -> slot.write(gl, 4097));
	}

	@Test
	void borrowedVulkanViewIsReleasedOnFailureAndSlicesAreReusedByLayout() {
		class Vk extends Buffer implements VulkanPersistentWriteAccess {
			@Override public ByteBuffer ephemera$borrowPersistentWrite(long offset, long length) { return memory; }
			@Override public void ephemera$releasePersistentWrite() { closes++; }
		}
		var slot = new InstanceBuffers.Slot();
		var vk = new Vk();
		slot.info = vk;
		slot.infoBytes = vk.size();
		assertThrows(IllegalStateException.class, () -> {
			try (var write = slot.write(vk, 48)) {
				throw new IllegalStateException();
			}
		});
		assertEquals(1, vk.closes);
		assertEquals(0, vk.mapped);
		assertSame(slot.uniform(256, 16, 256), slot.uniform(256, 16, 256));
		assertEquals(48L, slot.uniform(256, 48, 256).length());
		assertEquals(16L, slot.uniform(256, 16, 256).length());
	}
}
