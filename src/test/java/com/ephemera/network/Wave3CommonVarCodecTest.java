package com.ephemera.network;

import com.ephemera.core.network.FastVarInt;
import com.ephemera.engine.network.VarIntFastWriter;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import java.nio.ByteOrder;
import net.minecraft.network.VarInt;
import net.minecraft.network.VarLong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Parity harness for the VarInt/VarLong fast paths in {@code VarIntFastMixin}/
 * {@code VarLongFastMixin}: the unrolled {@code ephemera$fastRead}/{@code ephemera$fastWrite}
 * mirrors below are byte-for-byte the mixin algorithms, checked against the actual vanilla
 * static methods as the oracle (same bodies in MC 26.2 and 26.3).
 */
final class Wave3CommonVarCodecTest {
	private static final int[] INT_CORPUS = {
		0, 1, 2, 63, 64, 127, 128, 129, 255, 16383, 16384, 2097151, 2097152,
		268435455, 268435456, Integer.MAX_VALUE, -1, -2, Integer.MIN_VALUE,
		0x7ABCDEF, 0x3F001122
	};

	private static final long[] LONG_CORPUS = {
		0L, 1L, 127L, 128L, 16383L, 16384L, 2097151L, 2097152L, 268435455L, 268435456L,
		549755813887L, 549755813888L, Long.MAX_VALUE, -1L, -2L, Long.MIN_VALUE, -549755813888L
	};

	/** Exact mirror of VarIntFastMixin.ephemera$fastRead. */
	private static int fastRead(ByteBuf buf) {
		int readable = buf.readableBytes();
		if (readable >= 2) {
			int ri = buf.readerIndex();
			int b0 = buf.getByte(ri) & 0xFF;
			if ((b0 & 0x80) == 0) {
				buf.skipBytes(1);
				return b0;
			}
			int b1 = buf.getByte(ri + 1) & 0xFF;
			if ((b1 & 0x80) == 0) {
				buf.skipBytes(2);
				return (b0 & 0x7F) | ((b1 & 0x7F) << 7);
			}
			if (readable >= 5) {
				int b2 = buf.getByte(ri + 2) & 0xFF;
				if ((b2 & 0x80) == 0) {
					buf.skipBytes(3);
					return (b0 & 0x7F) | ((b1 & 0x7F) << 7) | ((b2 & 0x7F) << 14);
				}
				int b3 = buf.getByte(ri + 3) & 0xFF;
				if ((b3 & 0x80) == 0) {
					buf.skipBytes(4);
					return (b0 & 0x7F) | ((b1 & 0x7F) << 7) | ((b2 & 0x7F) << 14) | ((b3 & 0x7F) << 21);
				}
				int b4 = buf.getByte(ri + 4) & 0xFF;
				if ((b4 & 0x80) == 0) {
					buf.skipBytes(5);
					return (b0 & 0x7F) | ((b1 & 0x7F) << 7) | ((b2 & 0x7F) << 14) | ((b3 & 0x7F) << 21) | ((b4 & 0x7F) << 28);
				}
			}
		}
		return VarInt.read(buf);
	}

	/** Exact mirror of VarLongFastMixin.ephemera$fastWrite. */
	private static ByteBuf fastWrite(ByteBuf buf, long value) {
		if ((value & -128L) == 0L) {
			buf.writeByte((int) value);
			return buf;
		}
		buf.writeByte((int) ((value & 127L) | 128L));
		value >>>= 7;
		if ((value & -128L) == 0L) {
			buf.writeByte((int) value);
			return buf;
		}
		buf.writeByte((int) ((value & 127L) | 128L));
		value >>>= 7;
		if ((value & -128L) == 0L) {
			buf.writeByte((int) value);
			return buf;
		}
		return VarLong.write(buf, value);
	}

	@Test
	void fastReadMatchesVanillaForAllCorpusValues() {
		for (int value : INT_CORPUS) {
			ByteBuf full = Unpooled.buffer();
			VarInt.write(full, value);
			int len = full.readableBytes();
			assertTrueWithin(len, 1, 5, "corpus values must encode to 1..5 bytes");

			ByteBuf a = full.duplicate();
			ByteBuf b = full.duplicate();
			int va = VarInt.read(a);
			int vb = fastRead(b);
			assertEquals(va, vb, "value mismatch for " + value);
			assertEquals(a.readerIndex(), b.readerIndex(), "reader index mismatch for " + value);
			assertEquals(len, b.readerIndex());
		}
	}

	@Test
	void fastReadToleratesTrailingBytesAndAdvancesExactly() {
		// The fast path must not care what follows the varint in the buffer.
		for (int value : new int[] {0, 300, 100000, Integer.MAX_VALUE}) {
			ByteBuf buf = Unpooled.buffer();
			VarInt.write(buf, value);
			buf.writeLong(0xAABBCCDDL);
			int encoded = buf.readableBytes() - 8;

			ByteBuf a = buf.duplicate();
			ByteBuf b = buf.duplicate();
			assertEquals(VarInt.read(a), fastRead(b));
			assertEquals(encoded, b.readerIndex(), "fast read must stop exactly at the varint end");
			assertEquals(0xAABBCCDDL, b.readLong(), "trailing payload must be intact after the fast read");
		}
	}

	@Test
	void fastReadExceptionParityOnTruncatedInput() {
		for (int value : INT_CORPUS) {
			ByteBuf full = Unpooled.buffer();
			VarInt.write(full, value);
			int len = full.readableBytes();
			// Truncate to every shorter length: both paths must throw the same exception class
			// at the same reader index, or both succeed when the full encoding fits.
			for (int cut = 1; cut < len; cut++) {
				ByteBuf a = full.duplicate().readSlice(cut);
				ByteBuf b = full.duplicate().readSlice(cut);
				Object[] va = tryRead(a, true);
				Object[] vb = tryRead(b, false);
				assertEquals(va[0], vb[0], "outcome class mismatch for value " + value + " cut " + cut);
				assertEquals(a.readerIndex(), b.readerIndex(), "reader index mismatch after failure for " + value + " cut " + cut);
			}
		}
	}

	@Test
	void fastReadFallsThroughToTooBigForSixContinuationBytes() {
		// 5 continuation bytes + final byte: vanilla throws RuntimeException("VarInt too big")
		// after reading the 6th byte; the fast path peeks all five, sees no terminator, and
		// falls through with the reader index untouched.
		ByteBuf buf = Unpooled.buffer();
		for (int i = 0; i < 5; i++) {
			buf.writeByte(0x80 | 0x7F);
		}
		buf.writeByte(0x01);
		ByteBuf a = buf.duplicate();
		ByteBuf b = buf.duplicate();
		assertThrows(RuntimeException.class, () -> VarInt.read(a));
		assertThrows(RuntimeException.class, () -> fastRead(b));
		assertEquals(a.readerIndex(), b.readerIndex());
	}

	@Test
	void getByteSizeMatchesVanillaEverywhere() {
		for (int value : INT_CORPUS) {
			assertEquals(VarInt.getByteSize(value), FastVarInt.varIntByteSize(value));
		}
		// Table boundary sweep around every 7-bit group edge.
		for (int shift = 0; shift <= 31; shift++) {
			int edge = shift == 31 ? Integer.MAX_VALUE : (1 << shift) - 1;
			for (int delta = -2; delta <= 2; delta++) {
				int value = edge + delta;
				assertEquals(VarInt.getByteSize(value), FastVarInt.varIntByteSize(value), "value=" + value);
			}
		}
		for (long value : LONG_CORPUS) {
			assertEquals(VarLong.getByteSize(value), FastVarInt.varLongByteSize(value));
		}
		for (int shift = 0; shift <= 63; shift++) {
			long edge = shift == 63 ? Long.MAX_VALUE : (1L << shift) - 1;
			for (long delta = -2; delta <= 2; delta++) {
				long value = edge + delta;
				assertEquals(VarLong.getByteSize(value), FastVarInt.varLongByteSize(value), "value=" + value);
			}
		}
	}

	@Test
	void fastLongWriteMatchesVanillaByteForByte() {
		for (long value : LONG_CORPUS) {
			ByteBuf a = Unpooled.buffer();
			ByteBuf b = Unpooled.buffer();
			ByteBuf va = VarLong.write(a, value);
			ByteBuf vb = fastWrite(b, value);
			assertEquals(va, vb, "bytes mismatch for " + value);
			assertEquals(a.writerIndex(), b.writerIndex(), "writer index mismatch for " + value);
		}
		// Boundary sweep around every 7-bit group edge, including negative longs.
		for (int shift = 0; shift <= 63; shift++) {
			long edge = shift == 63 ? Long.MAX_VALUE : (1L << shift) - 1;
			for (long delta = -2; delta <= 2; delta++) {
				long value = edge + delta;
				ByteBuf a = Unpooled.buffer();
				ByteBuf b = Unpooled.buffer();
				VarLong.write(a, value);
				fastWrite(b, value);
				assertEquals(a, b, "bytes mismatch at edge " + value);
			}
		}
		// Multi-value stream: the fast path must compose with itself exactly like the loop.
		ByteBuf a = Unpooled.buffer();
		ByteBuf b = Unpooled.buffer();
		for (long value : LONG_CORPUS) {
			VarLong.write(a, value);
			fastWrite(b, value);
		}
		assertEquals(a, b);
	}

	@Test
	@SuppressWarnings("deprecation")
	void fastIntWriteMatchesVanillaAcrossBufferTypesAndSwappedOrder() {
		for (int value : INT_CORPUS) {
			ByteBuf expected = Unpooled.buffer();
			VarInt.write(expected, value);
			byte[] expectedBytes = new byte[expected.readableBytes()];
			expected.getBytes(0, expectedBytes);

			// Heap, direct, sliced, composite (big-endian): packed fast path must match vanilla byte-for-byte.
			ByteBuf heap = Unpooled.buffer();
			assertTrue(VarIntFastWriter.tryWrite(heap, value), "heap big-endian should use fast path for " + value);
			assertBufEquals(expectedBytes, heap, "heap " + value);

			ByteBuf direct = Unpooled.directBuffer();
			try {
				assertTrue(VarIntFastWriter.tryWrite(direct, value), "direct big-endian should use fast path for " + value);
				assertBufEquals(expectedBytes, direct, "direct " + value);
			} finally {
				direct.release();
			}

			ByteBuf backing = Unpooled.buffer(16);
			backing.writeInt(0xCAFEBABE);
			ByteBuf sliced = backing.slice(4, 12).writerIndex(0);
			assertTrue(VarIntFastWriter.tryWrite(sliced, value), "sliced big-endian should use fast path for " + value);
			assertBufEquals(expectedBytes, sliced, "sliced " + value);

			CompositeByteBuf composite = Unpooled.compositeBuffer();
			try {
				assertTrue(VarIntFastWriter.tryWrite(composite, value), "composite big-endian should use fast path for " + value);
				assertBufEquals(expectedBytes, composite, "composite " + value);
			} finally {
				composite.release();
			}

			// Little-endian swapped buffer: must decline packed write and fall back to vanilla without reversing bytes.
			ByteBuf swapped = Unpooled.buffer().order(ByteOrder.LITTLE_ENDIAN);
			assertFalse(VarIntFastWriter.tryWrite(swapped, value), "swapped little-endian must decline packed write for " + value);
			assertEquals(0, swapped.writerIndex(), "declined write must leave writerIndex untouched");
			VarInt.write(swapped, value);
			assertBufEquals(expectedBytes, swapped, "swapped fallback " + value);
			assertEquals(value, fastRead(swapped.duplicate()), "fastRead must decode swapped-order buffer for " + value);
		}
	}

	private static void assertBufEquals(byte[] expected, ByteBuf actual, String label) {
		assertEquals(expected.length, actual.readableBytes(), "length mismatch for " + label);
		for (int i = 0; i < expected.length; i++) {
			assertEquals(expected[i], actual.getByte(actual.readerIndex() + i), "byte[" + i + "] mismatch for " + label);
		}
	}

	private static void assertTrueWithin(int actual, int min, int max, String message) {
		if (actual < min || actual > max) {
			throw new AssertionError(message + " (was " + actual + ")");
		}
	}

	/** Returns {outcomeTag, value} where outcomeTag is 0 for success, 1 for any thrown exception. */
	private static Object[] tryRead(ByteBuf buf, boolean vanilla) {
		try {
			int v = vanilla ? VarInt.read(buf) : fastRead(buf);
			return new Object[] {0, v};
		} catch (Throwable t) {
			return new Object[] {1, t.getClass()};
		}
	}
}
