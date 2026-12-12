package com.ephemera.mixin.client.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.GpuFence;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import net.minecraft.client.renderer.DynamicGpuData;
import net.minecraft.client.renderer.MappableRingBuffer;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

/**
 * Covers Wave 22's {@link DynamicGpuDataStorageMappedFastMixin}:
 * <ul>
 *   <li>Direct std140 {@code ByteBuffer} write matches vanilla {@link DynamicGpuData.Transform#write}
 *       byte-for-byte.</li>
 *   <li>Repeated calls with equal values hit the snapshot cache without mapping the buffer and
 *       return the exact same cached {@link GpuBufferSlice}.</li>
 *   <li>Mutating a caller's scratch {@link Matrix4f} after writing does not corrupt the snapshot
 *       and forces a fresh UBO slot on the next call.</li>
 *   <li>{@code endFrame()} clears the snapshot so the next frame always writes slot 0.</li>
 * </ul>
 */
final class Wave22DynamicGpuDataTransform263Test {
	private static final int BLOCK_SIZE = 256;

	private static final class RecordingGpuBuffer implements GpuBuffer {
		final ByteBuffer backing;
		int mapCalls;

		RecordingGpuBuffer(int size) {
			this.backing = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
		}

		@Override
		public long size() {
			return backing.capacity();
		}

		@Override
		public int usage() {
			return GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_MAP_WRITE;
		}

		@Override
		public boolean isClosed() {
			return false;
		}

		@Override
		public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
			mapCalls++;
			ByteBuffer slice = backing.slice((int) offset, (int) length).order(ByteOrder.nativeOrder());
			return new GpuBufferSlice.MappedView(new GpuBufferSlice(this, offset, length), slice, () -> {});
		}

		@Override
		public void close() {}
	}

	private static MappableRingBuffer ringWithBuffer(GpuBuffer buf) throws Exception {
		Field unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
		unsafeField.setAccessible(true);
		Object unsafe = unsafeField.get(null);
		Method allocate = unsafe.getClass().getMethod("allocateInstance", Class.class);
		MappableRingBuffer ring = (MappableRingBuffer) allocate.invoke(unsafe, MappableRingBuffer.class);
		Field buffersField = MappableRingBuffer.class.getDeclaredField("buffers");
		buffersField.setAccessible(true);
		buffersField.set(ring, new GpuBuffer[] {buf, buf, buf});
		Field fencesField = MappableRingBuffer.class.getDeclaredField("fences");
		fencesField.setAccessible(true);
		fencesField.set(ring, new GpuFence[3]);
		Field currentField = MappableRingBuffer.class.getDeclaredField("current");
		currentField.setAccessible(true);
		currentField.setInt(ring, 0);
		return ring;
	}

	private static void setField(Object target, String name, Object value) throws Exception {
		Field f = target.getClass().getSuperclass().getDeclaredField(name);
		f.setAccessible(true);
		f.set(target, value);
	}

	@Test
	void fastWriteMatchesVanillaStd140LayoutAndSnapshotsCallerScratch() throws Exception {
		RecordingGpuBuffer gpuBuf = new RecordingGpuBuffer(BLOCK_SIZE * 8);
		DynamicGpuDataStorageMappedFastMixin<DynamicGpuData.Transform> storage =
			new DynamicGpuDataStorageMappedFastMixin<>() {};
		setField(storage, "blockSize", BLOCK_SIZE);
		setField(storage, "capacity", 8);
		setField(storage, "nextBlock", 0);
		setField(storage, "label", "Dynamic Transforms UBO");
		setField(storage, "ringBuffer", ringWithBuffer(gpuBuf));

		Matrix4f mv = new Matrix4f().translation(3.5f, -2.0f, 7.25f).rotateY(0.75f);
		Vector4f color = new Vector4f(0.25f, 0.5f, 0.75f, 1.0f);
		Vector3f offset = new Vector3f(1.25f, -4.5f, 9.0f);
		Matrix4f tex = new Matrix4f().scale(2.0f, 3.0f, 1.0f).translate(0.1f, 0.2f, 0.0f);

		// Reference bytes from vanilla DynamicGpuData.Transform.write(...)
		ByteBuffer expectedBuf = ByteBuffer.allocateDirect(BLOCK_SIZE).order(ByteOrder.nativeOrder());
		new DynamicGpuData.Transform(new Matrix4f(mv), new Vector4f(color), new Vector3f(offset), new Matrix4f(tex))
			.write(expectedBuf);
		byte[] expected = new byte[156];
		expectedBuf.position(0);
		expectedBuf.get(expected);

		GpuBufferSlice first = storage.ephemera$writeTransformFast(mv, color, offset, tex);
		assertEquals(0L, first.offset());
		assertEquals(BLOCK_SIZE, first.length());
		assertEquals(1, gpuBuf.mapCalls);

		byte[] actual = new byte[156];
		gpuBuf.backing.position(0);
		gpuBuf.backing.get(actual);
		assertArrayEquals(expected, actual);

		// Equal values hit snapshot cache: zero map calls and exact same cached slice instance.
		GpuBufferSlice hit = storage.ephemera$writeTransformFast(
			new Matrix4f(mv), new Vector4f(color), new Vector3f(offset), new Matrix4f(tex));
		assertSame(first, hit);
		assertEquals(1, gpuBuf.mapCalls);

		// Mutating caller's scratch Matrix4f in place must NOT alias the snapshot!
		mv.translate(10.0f, 0.0f, 0.0f);
		GpuBufferSlice second = storage.ephemera$writeTransformFast(mv, color, offset, tex);
		assertNotSame(first, second);
		assertEquals(BLOCK_SIZE, second.offset());
		assertEquals(2, gpuBuf.mapCalls);

		// A generic writeData() sets lastData non-null, which must invalidate the transform snapshot.
		setField(storage, "lastData", new DynamicGpuData.Transform(mv, color, offset, tex));
		GpuBufferSlice afterGeneric = storage.ephemera$writeTransformFast(mv, color, offset, tex);
		assertEquals(BLOCK_SIZE * 2L, afterGeneric.offset());
		assertEquals(3, gpuBuf.mapCalls);

		// endFrame resets nextBlock = 0, which must invalidate the snapshot and write slot 0
		// (reusing the cached slice for slot 0).
		setField(storage, "nextBlock", 0);
		setField(storage, "lastData", null);

		GpuBufferSlice nextFrame = storage.ephemera$writeTransformFast(mv, color, offset, tex);
		assertSame(first, nextFrame);
		assertEquals(4, gpuBuf.mapCalls);
	}
}
