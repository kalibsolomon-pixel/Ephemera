package com.ephemera.render.terrain;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import org.junit.jupiter.api.Test;

final class WaveLBatchIndirectSliceTest {
	private static final class FakeGpuBuffer extends GpuBuffer {
		boolean closed;
		int sliceCalls;

		FakeGpuBuffer(long size) {
			super(USAGE_INDIRECT_PARAMETERS, size);
		}

		@Override
		public boolean isClosed() {
			return closed;
		}

		@Override
		public void close() {
			closed = true;
		}

		@Override
		public GpuBufferSlice slice(long offset, long length) {
			sliceCalls++;
			return super.slice(offset, length);
		}

		@Override
		public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
			throw new UnsupportedOperationException();
		}
	}

	@Test
	void cachesIndirectSlicesAcrossThreeBufferRingAndEvictsClosedBuffers() {
		RegionalChunkBatchPlan.Batch batch = new RegionalChunkBatchPlan.Batch();
		FakeGpuBuffer b0 = new FakeGpuBuffer(4096);
		FakeGpuBuffer b1 = new FakeGpuBuffer(4096);
		FakeGpuBuffer b2 = new FakeGpuBuffer(4096);

		GpuBufferSlice s0 = batch.findOrCreateIndirectSlice(b0, 0, 200);
		GpuBufferSlice s1 = batch.findOrCreateIndirectSlice(b1, 0, 200);
		GpuBufferSlice s2 = batch.findOrCreateIndirectSlice(b2, 0, 200);
		assertEquals(1, b0.sliceCalls);
		assertEquals(1, b1.sliceCalls);
		assertEquals(1, b2.sliceCalls);

		// Steady-state frames rotating through the 3-buffer ring hit with zero allocations.
		for (int frame = 0; frame < 6; frame++) {
			assertSame(s0, batch.findOrCreateIndirectSlice(b0, 0, 200));
			assertSame(s1, batch.findOrCreateIndirectSlice(b1, 0, 200));
			assertSame(s2, batch.findOrCreateIndirectSlice(b2, 0, 200));
		}
		assertEquals(1, b0.sliceCalls);
		assertEquals(1, b1.sliceCalls);
		assertEquals(1, b2.sliceCalls);

		// Changing offset/length on b1 updates b1's slot in place without evicting b0 or b2.
		GpuBufferSlice s1Updated = batch.findOrCreateIndirectSlice(b1, 40, 240);
		assertNotSame(s1, s1Updated);
		assertEquals(40, s1Updated.offset());
		assertEquals(240, s1Updated.length());
		assertSame(s0, batch.findOrCreateIndirectSlice(b0, 0, 200));
		assertSame(s2, batch.findOrCreateIndirectSlice(b2, 0, 200));
		assertSame(s1Updated, batch.findOrCreateIndirectSlice(b1, 40, 240));
		assertEquals(1, b0.sliceCalls);
		assertEquals(2, b1.sliceCalls);
		assertEquals(1, b2.sliceCalls);

		// Closing b0 evicts its cached slot when another buffer is queried.
		b0.close();
		FakeGpuBuffer b3 = new FakeGpuBuffer(4096);
		GpuBufferSlice s3 = batch.findOrCreateIndirectSlice(b3, 0, 200);
		assertSame(b3, s3.buffer());
		for (GpuBufferSlice slot : batch.indirectSlices) {
			if (slot != null) {
				assertNotSame(b0, slot.buffer());
			}
		}

		batch.clearIndirectCache();
		for (GpuBufferSlice slot : batch.indirectSlices) {
			assertNull(slot);
		}
	}
}
