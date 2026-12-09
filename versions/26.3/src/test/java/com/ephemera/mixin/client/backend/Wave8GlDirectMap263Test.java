package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.MappedViewSlotIndex;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.opengl.DirectStateAccess;
import com.mojang.renderpearl.backend.opengl.GlBuffer;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the Wave 8A 26.3 {@link GlDirectBufferFlushMixin}: the slot index math, vanilla's exact
 * map validation order and messages (verified against the 26.3 {@code GlBuffer$Direct} bytecode),
 * cached slice/view reuse for block-aligned persistent maps, busy-slot fallback to fresh
 * allocations, refcount-faithful unmap at zero, and the mapping-identity kill switch.
 */
final class Wave8GlDirectMap263Test {
	private static final Field CONFIG_FIELD;
	private static final Field RENDER_THREAD_FIELD;
	private static final Field REF_COUNT_FIELD;

	static {
		try {
			CONFIG_FIELD = com.ephemera.EphemeraCommon.class.getDeclaredField("config");
			CONFIG_FIELD.setAccessible(true);
			RENDER_THREAD_FIELD = RenderSystem.class.getDeclaredField("renderThread");
			RENDER_THREAD_FIELD.setAccessible(true);
			REF_COUNT_FIELD = GlBuffer.class.getDeclaredField("mappingRefCount");
			REF_COUNT_FIELD.setAccessible(true);
		} catch (ReflectiveOperationException reflectionFailure) {
			throw new ExceptionInInitializerError(reflectionFailure);
		}
	}

	/** Counts GL map/unmap calls instead of touching a real GL context. */
	private static final class RecordingDsa extends DirectStateAccess {
		final AtomicInteger mapBufferRangeCalls = new AtomicInteger();
		final AtomicInteger unmapBufferCalls = new AtomicInteger();

		@Override
		public int createBuffer() {
			return 0;
		}

		@Override
		public void bufferData(int handle, long size, int usage) {}

		@Override
		public void bufferData(int handle, ByteBuffer data, int usage) {}

		@Override
		public void bufferSubData(int handle, long offset, ByteBuffer data, int usage) {}

		@Override
		public void bufferStorage(int handle, long size, int flags) {}

		@Override
		public void bufferStorage(int handle, ByteBuffer data, int flags) {}

		@Override
		public ByteBuffer mapBufferRange(int handle, long offset, long length, int flags, int usage) {
			mapBufferRangeCalls.incrementAndGet();
			return null;
		}

		@Override
		public void unmapBuffer(int handle, int usage) {
			unmapBufferCalls.incrementAndGet();
		}

		@Override
		public int createFrameBufferObject() {
			return 0;
		}

		@Override
		public void bindFrameBufferTextures(int handle, int[] colorTextures, int[] depthStencilTextures, int colorAttachmentCount, int depthAttachment, int stencilAttachment) {}

		@Override
		public void blitFrameBuffers(int sourceHandle, int destHandle, int sourceX0, int sourceY0, int sourceX1, int sourceY1, int destX0, int destY0, int destX1, int destY1, int mask, int filter) {}

		@Override
		public void flushMappedBufferRange(int handle, long offset, long length, int usage) {}

		@Override
		public void copyBufferSubData(int sourceHandle, int destHandle, long sourceOffset, long destOffset, long length) {}
	}

	private RecordingDsa dsa;
	private Thread previousRenderThread;
	private Object previousConfig;

	@BeforeEach
	void seedStatics() throws Exception {
		previousRenderThread = (Thread) RENDER_THREAD_FIELD.get(null);
		previousConfig = CONFIG_FIELD.get(null);
		CONFIG_FIELD.set(null, new com.ephemera.core.config.EphemeraConfig());
		RENDER_THREAD_FIELD.set(null, Thread.currentThread());
	}

	@AfterEach
	void restoreStatics() throws Exception {
		RENDER_THREAD_FIELD.set(null, previousRenderThread);
		CONFIG_FIELD.set(null, previousConfig);
	}

	/**
	 * Builds the mixin instance with its shadow state as the real {@code GlBuffer$Direct} would
	 * hold it: {@code mappedBuffer} already populated (as after vanilla's permanent {@code <init>}
	 * map) and {@code mappingRefCount} at 1 for persistent buffers.
	 */
	private GlDirectBufferFlushMixin buffer(int usage, long size, int handle, boolean canPersistentMap, int refCount)
			throws Exception {
		// The anonymous subclass supplies the GpuBuffer abstract members that live on the mixin
		// target class in production (Direct.isClosed/close); the test mirrors their state.
		GlDirectBufferFlushMixin instance = new GlDirectBufferFlushMixin(usage, size, handle, canPersistentMap) {
			boolean closed;

			@Override
			public boolean isClosed() {
				return closed;
			}

			@Override
			public void close() {
				closed = true;
			}
		};
		setField(instance, "dsa", dsa = new RecordingDsa());
		setField(instance, "mappingFlags", 1 | 2 | 192);
		setField(instance, "mappedBuffer", ByteBuffer.allocateDirect((int) Math.min(size, 1 << 20)));
		REF_COUNT_FIELD.setInt(instance, refCount);
		return instance;
	}

	/** A persistently mapped buffer, as vanilla's {@code <init>} leaves it (refcount 1). */
	private GlDirectBufferFlushMixin persistentBuffer() throws Exception {
		return buffer(3, 256L * 2048, 42, true, 1);
	}

	private void setField(Object target, String name, Object value) throws Exception {
		Field field = GlDirectBufferFlushMixin.class.getDeclaredField(name);
		field.setAccessible(true);
		field.set(target, value);
	}

	private Object getField(Object target, String name) throws Exception {
		Field field = GlDirectBufferFlushMixin.class.getDeclaredField(name);
		field.setAccessible(true);
		return field.get(target);
	}

	private int refCount(GlDirectBufferFlushMixin buffer) throws IllegalAccessException {
		return REF_COUNT_FIELD.getInt(buffer);
	}

	private void markClosed(GlDirectBufferFlushMixin buffer) throws Exception {
		// The anonymous subclass's isClosed() stands in for the target class's closed flag.
		Field field = buffer.getClass().getDeclaredField("closed");
		field.setAccessible(true);
		field.setBoolean(buffer, true);
	}

	@Test
	void slotIndexMatchesVanillaAlignability() {
		assertEquals(0, MappedViewSlotIndex.index(0L, 256L));
		assertEquals(1, MappedViewSlotIndex.index(256L, 256L));
		assertEquals(3, MappedViewSlotIndex.index(768L, 256L));
		assertEquals(-1, MappedViewSlotIndex.index(100L, 256L));
		assertEquals(-1, MappedViewSlotIndex.index(0L, 0L));
		assertEquals(-1, MappedViewSlotIndex.index(0L, -256L));
		assertEquals(-1, MappedViewSlotIndex.index(2048L * 256L, 256L));

		assertEquals(0, MappedViewSlotIndex.index(0L, 96L));
		assertEquals(1, MappedViewSlotIndex.index(96L, 96L));
		assertEquals(-1, MappedViewSlotIndex.index(48L, 96L));
		assertEquals(-1, MappedViewSlotIndex.index(2048L * 96L, 96L));
	}

	@Test
	void cachedPersistentMapsReuseSliceAndView() throws Exception {
		GlDirectBufferFlushMixin buffer = persistentBuffer();

		GpuBufferSlice.MappedView first = buffer.map(0L, 256L, false, true);
		GpuBufferSlice.MappedView second = buffer.map(256L, 256L, false, true);
		assertNotSame(first.slice(), second.slice());
		assertNotSame(first.data(), second.data());
		assertEquals(3, refCount(buffer));

		// Free slot 0; its cached slice and view survive the close.
		first.close();
		second.close();
		assertEquals(1, refCount(buffer));
		GpuBufferSlice.MappedView repeat = buffer.map(0L, 256L, false, true);
		assertSame(first.slice(), repeat.slice());
		assertSame(first.data(), repeat.data());

		repeat.close();
		// Persistent: refcount returns to the permanent <init> mapping, no GL unmap, and the
		// mapping stays alive.
		assertEquals(1, refCount(buffer));
		assertEquals(0, dsa.unmapBufferCalls.get());
		assertNotNull(getField(buffer, "mappedBuffer"));
	}

	@Test
	void reusedViewsResetPositionAndLimit() throws Exception {
		GlDirectBufferFlushMixin buffer = persistentBuffer();

		GpuBufferSlice.MappedView view = buffer.map(512L, 256L, false, true);
		ByteBuffer data = view.data();
		assertEquals(0, data.position());
		assertEquals(256, data.limit());
		data.position(128);
		view.close();

		GpuBufferSlice.MappedView again = buffer.map(512L, 256L, false, true);
		assertSame(data, again.data());
		assertEquals(0, again.data().position());
		assertEquals(256, again.data().limit());
		again.close();
	}

	@Test
	void busySlotFallsBackToFreshAllocations() throws Exception {
		GlDirectBufferFlushMixin buffer = persistentBuffer();

		GpuBufferSlice.MappedView first = buffer.map(0L, 256L, false, true);
		GpuBufferSlice.MappedView overlap = buffer.map(0L, 256L, false, true);
		assertNotSame(first.slice(), overlap.slice());
		assertNotSame(first.data(), overlap.data());
		assertEquals(3, refCount(buffer));

		first.close();
		GpuBufferSlice.MappedView afterRelease = buffer.map(0L, 256L, false, true);
		assertSame(first.slice(), afterRelease.slice());
		assertSame(first.data(), afterRelease.data());

		afterRelease.close();
		overlap.close();
		assertEquals(1, refCount(buffer));
	}

	@Test
	void nonPersistentBuffersNeverCacheAndUnmapAtZero() throws Exception {
		GlDirectBufferFlushMixin buffer = buffer(GpuBuffer.USAGE_MAP_WRITE, 1024L, 7, false, 0);

		GpuBufferSlice.MappedView first = buffer.map(0L, 256L, false, true);
		GpuBufferSlice.MappedView second = buffer.map(256L, 256L, false, true);
		assertNotSame(first.slice(), second.slice());
		assertEquals(2, refCount(buffer));
		// No view slots were claimed, so the GL layer was never asked to map.
		assertEquals(0, dsa.mapBufferRangeCalls.get());

		first.close();
		assertEquals(1, refCount(buffer));
		assertEquals(0, dsa.unmapBufferCalls.get());

		second.close();
		assertEquals(0, refCount(buffer));
		assertEquals(1, dsa.unmapBufferCalls.get());
		assertNull(getField(buffer, "mappedBuffer"));
	}

	@Test
	void closingAMappedViewTwiceUnmapsOnlyOnce() throws Exception {
		GlDirectBufferFlushMixin buffer = buffer(GpuBuffer.USAGE_MAP_WRITE, 1024L, 7, false, 0);
		GpuBufferSlice.MappedView view = buffer.map(0L, 256L, false, true);
		view.close();
		view.close();
		assertEquals(0, refCount(buffer));
		assertEquals(1, dsa.unmapBufferCalls.get());
	}

	@Test
	void mapValidationMatchesVanillaByteForByte() throws Exception {
		IllegalStateException closed = assertThrows(IllegalStateException.class,
			() -> {
				GlDirectBufferFlushMixin buffer = persistentBuffer();
				markClosed(buffer);
				buffer.map(0L, 256L, false, true);
			});
		assertEquals("Buffer already closed", closed.getMessage());

		GlDirectBufferFlushMixin small = buffer(3, 256L, 42, true, 1);

		IllegalArgumentException noMode = assertThrows(IllegalArgumentException.class, () -> small.map(0L, 256L, false, false));
		assertEquals("At least read or write must be true", noMode.getMessage());

		IllegalStateException notReadable = assertThrows(IllegalStateException.class,
			() -> buffer(GpuBuffer.USAGE_MAP_WRITE, 1024L, 1, false, 0).map(0L, 256L, true, false));
		assertEquals("Buffer is not readable", notReadable.getMessage());

		IllegalStateException notWritable = assertThrows(IllegalStateException.class,
			() -> buffer(GpuBuffer.USAGE_MAP_READ, 1024L, 1, false, 0).map(0L, 256L, false, true));
		assertEquals("Buffer is not writable", notWritable.getMessage());

		IllegalArgumentException overflow = assertThrows(IllegalArgumentException.class, () -> small.map(0L, 300L, false, true));
		assertEquals("Cannot map more data than this buffer can hold (attempting to map 300 bytes at offset 0 from 256 size buffer)",
			overflow.getMessage());

		IllegalArgumentException negative = assertThrows(IllegalArgumentException.class, () -> small.map(-4L, 256L, false, true));
		assertEquals("Offset or length must be positive integer values", negative.getMessage());

		// The 2GB guard sits between the overflow and negativity checks: a 4GiB buffer passes the
		// size check but a 2GiB range still fails.
		IllegalArgumentException twoGig = assertThrows(IllegalArgumentException.class,
			() -> buffer(3, 1L << 32, 9, true, 1).map(0L, 1L << 31, false, true));
		assertEquals("Mapping buffers larger than 2GB is not supported", twoGig.getMessage());

		// Nothing above reached the refcount increment or the GL layer.
		assertEquals(1, refCount(small));
		assertEquals(0, dsa.mapBufferRangeCalls.get());
	}

	@Test
	void uncachedRangesAlwaysAllocateFresh() throws Exception {
		GlDirectBufferFlushMixin buffer = persistentBuffer();

		GpuBufferSlice.MappedView first = buffer.map(16L, 96L, false, true);
		GpuBufferSlice.MappedView second = buffer.map(16L, 96L, false, true);
		assertNotSame(first.slice(), second.slice());
		assertNotSame(first.data(), second.data());
		first.close();
		second.close();
		assertEquals(1, refCount(buffer));
	}

	@Test
	void aMovedMappingDisablesTheViewCache() throws Exception {
		GlDirectBufferFlushMixin buffer = persistentBuffer();
		GpuBufferSlice.MappedView first = buffer.map(0L, 256L, false, true);
		first.close();

		// A persistent mapping never moves; simulate a remap and make sure we stop caching
		// instead of handing out views of stale memory.
		setField(buffer, "mappedBuffer", ByteBuffer.allocateDirect(2048));
		GpuBufferSlice.MappedView second = buffer.map(256L, 256L, false, true);
		GpuBufferSlice.MappedView third = buffer.map(256L, 256L, false, true);
		assertNotSame(second.slice(), third.slice());
		assertNotSame(second.data(), third.data());
		assertTrue((boolean) getField(buffer, "ephemera$viewCacheDisabled"));
		second.close();
		third.close();
	}

	@Test
	void offThreadMapsNeverClaimSlots() throws Exception {
		RENDER_THREAD_FIELD.set(null, null);
		GlDirectBufferFlushMixin buffer = persistentBuffer();

		GpuBufferSlice.MappedView first = buffer.map(0L, 256L, false, true);
		GpuBufferSlice.MappedView second = buffer.map(0L, 256L, false, true);
		assertNotSame(first.slice(), second.slice());
		assertNotSame(first.data(), second.data());
		first.close();
		second.close();
	}
}
