package com.ephemera.mixin.client.backend;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Covers the Wave 6B {@link GlDirectBufferFlushMixin} slot-index fast path: power-of-two lengths
 * (the DynamicUniformStorage 256-byte UBO pattern) must index by shift with exactly the same slot
 * number as the division path, non-aligned offsets must still fall back, and the cached render
 * thread latch must gate off-thread callers.
 */
final class Wave6AllocSlotIndexTest {
	private GlDirectBufferFlushMixin buffer;
	private Thread previousRenderThread;

	@BeforeEach
	void createBufferAndAdoptRenderThread() throws Exception {
		// canPersistentMap=false keeps GlBuffer's constructor allocation-only; the mapping the
		// slot cache reads is installed directly as a shadowed field. The remaining GpuBuffer
		// abstracts are stubbed because the mixin leaves them to the real GlBuffer.Direct.
		buffer = new GlDirectBufferFlushMixin(2, 65536L, 1, false) {
			@Override
			public boolean isClosed() {
				return false;
			}

			@Override
			public void close() {
			}
		};
		Field mapping = GlDirectBufferFlushMixin.class.getDeclaredField("mappedBuffer");
		mapping.setAccessible(true);
		mapping.set(buffer, ByteBuffer.allocateDirect(65536).order(java.nio.ByteOrder.LITTLE_ENDIAN));
		previousRenderThread = (Thread) renderThreadField().get(null);
		renderThreadField().set(null, Thread.currentThread());
	}

	@AfterEach
	void restoreRenderThreadLatch() throws Exception {
		renderThreadField().set(null, previousRenderThread);
	}

	private static Field renderThreadField() throws Exception {
		Field f = GlDirectBufferFlushMixin.class.getDeclaredField("ephemera$renderThread");
		f.setAccessible(true);
		return f;
	}

	private static Field field(String name) throws Exception {
		Field f = GlDirectBufferFlushMixin.class.getDeclaredField(name);
		f.setAccessible(true);
		return f;
	}

	private void releaseSlot(int slot) throws Exception {
		boolean[] busy = (boolean[]) field("ephemera$busyViews").get(buffer);
		busy[slot] = false;
	}

	@Test
	void powerOfTwoLengthsIndexByShiftWithVanillaSlotNumbers() throws Exception {
		assertEquals(0, buffer.ephemera$acquireViewSlot(0L, 256L));
		releaseSlot(0);
		assertEquals(3, buffer.ephemera$acquireViewSlot(768L, 256L), "768 / 256 must land in slot 3");
		releaseSlot(3);
		assertEquals(15, buffer.ephemera$acquireViewSlot(3840L, 256L));
		releaseSlot(15);
		assertEquals(1, buffer.ephemera$acquireViewSlot(2048L, 2048L), "single-block maps index their own slot");
		releaseSlot(1);
	}

	@Test
	void nonPowerOfTwoLengthsKeepTheDivisionPath() throws Exception {
		assertEquals(2, buffer.ephemera$acquireViewSlot(192L, 96L), "192 / 96 must land in slot 2");
		releaseSlot(2);
		assertEquals(-1, buffer.ephemera$acquireViewSlot(100L, 96L), "unaligned offsets stay rejected");
		assertEquals(-1, buffer.ephemera$acquireViewSlot(96L, 97L));
	}

	@Test
	void unalignedPowerOfTwoOffsetsAreRejectedWithoutDividing() {
		assertEquals(-1, buffer.ephemera$acquireViewSlot(768L + 16L, 256L));
		assertEquals(-1, buffer.ephemera$acquireViewSlot(1L, 2L));
	}

	@Test
	void nonPositiveAndOversizedRangesAndDisabledCachesFallBack() throws Exception {
		assertEquals(-1, buffer.ephemera$acquireViewSlot(0L, 0L));
		Field maxViews = GlDirectBufferFlushMixin.class.getDeclaredField("EPHEMERA$MAX_CACHED_VIEWS");
		maxViews.setAccessible(true);
		assertEquals(2048, maxViews.getInt(null));
		assertEquals(-1, buffer.ephemera$acquireViewSlot(2048L * 256L, 256L),
			"the first slot past the cap must fall back to fresh allocations");

		Field disabled = field("ephemera$viewCacheDisabled");
		disabled.set(buffer, true);
		assertEquals(-1, buffer.ephemera$acquireViewSlot(0L, 256L));
		disabled.set(buffer, false);
	}

	@Test
	void busySlotsAndForeignThreadsFallBackToFreshViews() throws Exception {
		int first = buffer.ephemera$acquireViewSlot(512L, 256L);
		assertEquals(2, first);
		assertEquals(-1, buffer.ephemera$acquireViewSlot(512L, 256L), "a slot owned by an open view must not re-lend");
		releaseSlot(first);

		renderThreadField().set(null, new Thread("other"));
		assertEquals(-1, buffer.ephemera$acquireViewSlot(512L, 256L),
			"off-thread callers must never touch the render-thread view cache");
		renderThreadField().set(null, Thread.currentThread());
	}

	@Test
	void cachedViewsResetToPositionZeroWithStableOrder() throws Exception {
		int slot = buffer.ephemera$acquireViewSlot(256L, 256L);
		assertTrue(slot >= 0);
		ByteBuffer view = ((ByteBuffer[]) field("ephemera$cachedViews").get(buffer))[slot];
		assertEquals(0, view.position());
		assertEquals(256, view.limit());

		view.putLong(0x1122334455667788L);
		assertEquals(8, view.position(), "the caller moved the view");
		releaseSlot(slot);

		assertEquals(slot, buffer.ephemera$acquireViewSlot(256L, 256L));
		ByteBuffer reacquired = ((ByteBuffer[]) field("ephemera$cachedViews").get(buffer))[slot];
		assertSame(view, reacquired, "the slot must hand back the same cached view");
		assertEquals(0, reacquired.position(), "re-acquisition must clear the view");
		assertEquals(256, reacquired.limit());
	}

	@Test
	void sliceCacheSurvivesAcrossAcquisitions() throws Exception {
		int slot = buffer.ephemera$acquireViewSlot(768L, 256L);
		GpuBufferSlice first = cachedSlice(slot);
		releaseSlot(slot);
		assertEquals(slot, buffer.ephemera$acquireViewSlot(768L, 256L));
		assertSame(first, cachedSlice(slot), "the cached slice for the slot must be reused across maps");
	}

	private GpuBufferSlice cachedSlice(int slot) throws Exception {
		return ((GpuBufferSlice[]) field("ephemera$cachedSlices").get(buffer))[slot];
	}
}
