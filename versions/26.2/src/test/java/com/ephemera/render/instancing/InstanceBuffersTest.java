package com.ephemera.render.instancing;

import com.ephemera.core.render.RetiringPool;
import com.ephemera.render.instancing.InstanceBuffers.Slot;
import com.ephemera.render.backend.GlWriteLease;
import com.ephemera.render.backend.VulkanPersistentWriteAccess;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;
import static org.junit.jupiter.api.Assertions.*;

final class InstanceBuffersTest {
	@Test
	void smallUploadLeavesTheOnlyLargePairForTheNextDraw() {
		for (boolean largeInfo : new boolean[]{false, true}) {
			var pool = new RetiringPool<Slot>(new RetiringPool.Retirement<>() {
				@Override public boolean done(Slot slot) { return slot.fence == null; }
				@Override public void destroy(Slot slot) { fail("Both upload pairs fit this frame"); }
			}, 32);
			Slot small = new Slot();
			small.texelBytes = 65536;
			small.infoBytes = 4096;
			Slot large = new Slot();
			large.texelBytes = largeInfo ? 65536 : 131072;
			large.infoBytes = largeInfo ? 8192 : 4096;
			pool.created();
			pool.created();
			// Recycle in reverse acquisition order, as can happen across render passes.
			pool.retire(large);
			pool.retire(small);
			for (int frame = 0; frame < 100; frame++) {
				Slot first = InstanceBuffers.takeReusable(pool, 1024, 262144, 16);
				Slot second = InstanceBuffers.takeReusable(pool, large.texelBytes, 524288, large.infoBytes);
				assertNotNull(second, "Unnecessary pair of GPU buffer allocations on frame " + frame);
				assertSame(small, first);
				assertSame(large, second);
				pool.retire(second);
				pool.retire(first);
			}
		}
	}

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
