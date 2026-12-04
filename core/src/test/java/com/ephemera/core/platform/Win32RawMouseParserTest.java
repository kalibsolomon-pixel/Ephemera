package com.ephemera.core.platform;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Win32RawMouseParserTest {
	private static int putMouseRecord(ByteBuffer buf, int offset, int dwSize, int usFlags, int dx, int dy) {
		buf.putInt(offset, Win32RawMouseParser.RIM_TYPEMOUSE);
		buf.putInt(offset + 4, dwSize);
		buf.putLong(offset + 8, 0x1234L);
		buf.putLong(offset + 16, 0L);
		buf.putShort(offset + 24, (short) usFlags);
		buf.putInt(offset + 36, dx);
		buf.putInt(offset + 40, dy);
		return (offset + dwSize + 7) & ~7;
	}

	@Test
	void coalescesMultipleRelativeMousePacketsWithAlignment() {
		ByteBuffer buf = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN);
		int off = 0;
		off = putMouseRecord(buf, off, 48, 0, 12, -5);
		// Non-multiple-of-8 dwSize (50) must advance to 8-byte boundary (+56).
		off = putMouseRecord(buf, off, 50, 0, -3, 19);
		// Non-mouse record (keyboard, dwType = 1, dwSize = 40) must be skipped cleanly.
		buf.putInt(off, 1);
		buf.putInt(off + 4, 40);
		off = (off + 40 + 7) & ~7;
		off = putMouseRecord(buf, off, 48, 0, 7, -14);

		Win32RawMouseParser.BatchResult out = new Win32RawMouseParser.BatchResult();
		Win32RawMouseParser.parseBuffer(buf, off, 4, out);

		assertFalse(out.sawAbsolute);
		assertEquals(3, out.mousePackets);
		assertEquals(16L, out.dx);
		assertEquals(0L, out.dy);
	}

	@Test
	void detectsAbsolutePointerAndBailsOut() {
		ByteBuffer buf = ByteBuffer.allocate(256).order(ByteOrder.LITTLE_ENDIAN);
		int off = 0;
		off = putMouseRecord(buf, off, 48, 0, 4, 4);
		off = putMouseRecord(buf, off, 48, Win32RawMouseParser.MOUSE_MOVE_ABSOLUTE, 32768, 32768);

		Win32RawMouseParser.BatchResult out = new Win32RawMouseParser.BatchResult();
		Win32RawMouseParser.parseBuffer(buf, off, 2, out);

		assertTrue(out.sawAbsolute);
	}

	@Test
	void ignoresTruncatedOrCorruptRecordSizeSafely() {
		ByteBuffer buf = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN);
		int off = putMouseRecord(buf, 0, 48, 0, 9, -2);
		// Corrupt second record with dwSize = 0
		buf.putInt(off, Win32RawMouseParser.RIM_TYPEMOUSE);
		buf.putInt(off + 4, 0);

		Win32RawMouseParser.BatchResult out = new Win32RawMouseParser.BatchResult();
		Win32RawMouseParser.parseBuffer(buf, 128, 2, out);

		assertFalse(out.sawAbsolute);
		assertEquals(1, out.mousePackets);
		assertEquals(9L, out.dx);
		assertEquals(-2L, out.dy);
	}
}
