package com.ephemera.core.platform;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Win32RawMouseParserTest {
	@Test
	void reversalBeforeTheRetainedTailCannotDelayAim() {
		var mouse = new RawMouseResampler();
		var batch = new Win32RawMouseParser.BatchResult();
		var buffer = ByteBuffer.allocate(48 * 18).order(ByteOrder.LITTLE_ENDIAN);
		mouse.add(1, 0, 1, 125_000L);
		mouse.add(1, 0, 1, 250_000L);
		mouse.sample(250_000L);
		assertEquals(1, mouse.dx());
		for (int i = 0; i < 18; i++) putMouseRecord(buffer, i * 48, 48, 0, i == 0 ? -3 : 1, 0);
		Win32RawMouseParser.parseBuffer(buffer, buffer.capacity(), 18, batch);
		mouse.add(batch, 2_500_000L);
		mouse.sample(2_500_000L);
		assertEquals(15, mouse.dx());
		mouse.sample(3_500_000L);
		assertEquals(0, mouse.dx());
	}

	@Test
	void directAimPreservesEveryCountAcrossPollingAndRefreshRates() {
		var batch = new Win32RawMouseParser.BatchResult();
		var buffer = ByteBuffer.allocate(48 * 64).order(ByteOrder.LITTLE_ENDIAN);
		for (int hz : new int[]{125, 250, 500, 1000, 2000, 4000, 8000}) {
			for (int fps : new int[]{144, 240, 360, 480}) {
				int sent = 0;
				for (int frame = 1; frame <= fps; frame++) {
					int count = frame * hz / fps - sent;
					int expected = 0;
					for (int i = 0; i < count; i++) {
						int x = (sent++ / 9 % 2 == 0 ? 1 : -1) * (i % 5 + 1);
						putMouseRecord(buffer, i * 48, 48, 0, x, -x);
						expected += x;
					}
					Win32RawMouseParser.parseBuffer(buffer, count * 48, count, batch, false);
					assertEquals(count, batch.mousePackets);
					assertEquals(expected, batch.dx);
					assertEquals(-expected, batch.dy);
				}
				assertEquals(hz, sent);
			}
		}
	}

	@Test
	void aChangingTurnHasTheSameTravelWhenWindowsGroupsReports() {
		for (boolean capped : new boolean[]{false, true}) {
			var separate = new RawMouseResampler();
			var grouped = new RawMouseResampler();
			var batch = new Win32RawMouseParser.BatchResult();
			var buffer = ByteBuffer.allocate(8 * 48).order(ByteOrder.LITTLE_ENDIAN);
			for (int i = 1; i <= 30; i++) {
				separate.add(4, -1, 1, i * 125_000L);
				grouped.add(4, -1, 1, i * 125_000L);
			}
			separate.sample(3_750_000, capped ? 4_500_000 : 0);
			grouped.sample(3_750_000, capped ? 4_500_000 : 0);
			int offset = 0;
			for (int i = 1; i <= 8; i++) {
				int x = i <= 4 ? 4 : 1;
				int y = i <= 4 ? -1 : -3;
				offset = putMouseRecord(buffer, offset, 48, 0, x, y);
				separate.add(x, y, 1, (30 + i) * 125_000L);
			}
			Win32RawMouseParser.parseBuffer(buffer, offset, 8, batch);
			grouped.add(batch, 4_750_000);
			for (long now : new long[]{4_750_000, 4_812_500, 5_750_000}) {
				long deadline = capped ? now + 400_000 : 0;
				separate.sample(now, deadline);
				grouped.sample(now, deadline);
				assertEquals(separate.dx(), grouped.dx(), 1e-8, "X travel at " + now);
				assertEquals(separate.dy(), grouped.dy(), 1e-8, "Y travel at " + now);
			}
		}
	}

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
	void reversalInABatchReleasesAllPriorMotionEvenIfTheNewCountsCancel() {
		var buffer = ByteBuffer.allocate(96).order(ByteOrder.LITTLE_ENDIAN);
		var batch = new Win32RawMouseParser.BatchResult();
		for (int back : new int[]{-2, -4, -6}) {
			var mouse = new RawMouseResampler();
			mouse.add(3, 0, 1, 125_000);
			mouse.add(3, 0, 1, 250_000);
			mouse.sample(250_000, 1_000_000);
			assertEquals(3, mouse.dx());
			putMouseRecord(buffer, 0, 48, 0, 4, 0);
			putMouseRecord(buffer, 48, 48, 0, back, 0);
			Win32RawMouseParser.parseBuffer(buffer, 96, 2, batch);
			mouse.add(batch, 500_000);
			mouse.sample(500_000, 1_010_000);
			assertEquals(3 + 4 + back, mouse.dx(), "reversal " + back);
			mouse.sample(2_000_000);
			assertEquals(0, mouse.dx());
		}
	}

	@Test
	void latePairsPreserveTheSpeedOfASteadyTurn() {
		var buffer = ByteBuffer.allocate(96).order(ByteOrder.LITTLE_ENDIAN);
		var batch = new Win32RawMouseParser.BatchResult();
		putMouseRecord(buffer, 0, 48, 0, 1, -2);
		putMouseRecord(buffer, 48, 48, 0, 1, -2);
		Win32RawMouseParser.parseBuffer(buffer, 96, 2, batch);
		for (long period : new long[]{1_000_000, 500_000, 250_000, 125_000}) {
			var mouse = new RawMouseResampler();
			mouse.add(1, -2, 1, period);
			mouse.add(1, -2, 1, 2 * period);
			mouse.sample(2 * period);
			mouse.add(batch, 4 * period + period * 2 / 5);
			mouse.sample(4 * period + period / 2);
			assertEquals(2.5, mouse.dx(), 0.1, "period " + period);
			assertEquals(-2 * mouse.dx(), mouse.dy(), 1e-8);
			double travel = mouse.dx();
			mouse.add(1, -2, 1, 5 * period);
			mouse.sample(5 * period + period / 2);
			assertEquals(1, mouse.dx(), 0.1, "recovery at " + period);
			travel += mouse.dx();
			mouse.sample(5 * period + 1_000_000);
			assertEquals(4, travel + mouse.dx(), 1e-8);
		}
	}

	@Test
	void aNewPollingRateAppliesImmediatelyToGroupedMotion() {
		var buffer = ByteBuffer.allocate(96).order(ByteOrder.LITTLE_ENDIAN);
		var batch = new Win32RawMouseParser.BatchResult();
		putMouseRecord(buffer, 0, 48, 0, 1, -2);
		putMouseRecord(buffer, 48, 48, 0, 1, -2);
		Win32RawMouseParser.parseBuffer(buffer, 96, 2, batch);
		for (long oldPeriod : new long[]{1_000_000, 500_000, 250_000, 125_000}) {
			for (long newPeriod : new long[]{1_000_000, 500_000, 250_000, 125_000, 2_000_000}) {
				var mouse = new RawMouseResampler();
				mouse.add(1, -2, 1, oldPeriod);
				mouse.add(1, -2, 1, 2 * oldPeriod);
				mouse.sample(2 * oldPeriod);
				long end = 2 * oldPeriod + 2 * newPeriod;
				mouse.add(batch, end);
				mouse.sample(end + newPeriod / 2);
				assertEquals(newPeriod == 2_000_000 ? 3 : 2.5, mouse.dx(), 1e-8);
				assertEquals(-2 * mouse.dx(), mouse.dy(), 1e-8);
			}
		}
	}

	@Test
	void aLateBatchDoesNotRestartTheClockOfAnEightKilohertzTurn() {
		var buffer = ByteBuffer.allocate(8 * 48).order(ByteOrder.LITTLE_ENDIAN);
		var batch = new Win32RawMouseParser.BatchResult();
		for (int count = 2; count <= 8; count++) {
			var mouse = new RawMouseResampler();
			for (int j = 1; j <= 24; j++) mouse.add(1, -2, 1, j * 125_000L);
			mouse.sample(3_000_000);
			int offset = 0;
			for (int j = 0; j < count; j++) offset = putMouseRecord(buffer, offset, 48, 0, 1, -2);
			Win32RawMouseParser.parseBuffer(buffer, offset, count, batch);
			long last = 3_000_000L + count * 125_000L;
			mouse.add(batch, last + 80_000);
			mouse.sample(last + 90_000);
			assertEquals(count + 0.72, mouse.dx(), 0.25, "batch size " + count);
			assertEquals(-2 * mouse.dx(), mouse.dy(), 1e-8);
		}
	}

	@Test
	void buttonPacketsDoNotChangeMouseTravelOrReleaseHeldCounts() {
		var buffer = ByteBuffer.allocate(3 * 48).order(ByteOrder.LITTLE_ENDIAN);
		var batch = new Win32RawMouseParser.BatchResult();
		var mouse = new RawMouseResampler();
		mouse.add(2, -1, 1, 125_000);
		mouse.add(2, -1, 1, 250_000);
		putMouseRecord(buffer, 0, 48, 0, 2, -1);
		putMouseRecord(buffer, 48, 48, 0, 0, 0);
		putMouseRecord(buffer, 96, 48, 0, 2, -1);
		Win32RawMouseParser.parseBuffer(buffer, 144, 3, batch);
		assertEquals(3, batch.mousePackets);
		mouse.add(batch, 500_000);
		mouse.sample(500_000);
		assertEquals(6, mouse.dx());
		assertEquals(-3, mouse.dy());
		putMouseRecord(buffer, 0, 48, 0, 0, 0);
		Win32RawMouseParser.parseBuffer(buffer, 96, 2, batch);
		assertFalse(batch.hasMotion());
		mouse.add(batch, 510_000);
		mouse.sample(562_500);
		assertEquals(1, mouse.dx());
		assertEquals(-0.5, mouse.dy());
	}

	@Test
	void groupedMotionMatchesIndividualPacketsAcrossPollingRatesAndRingWraps() {
		var buffer = ByteBuffer.allocate(48 * 48).order(ByteOrder.LITTLE_ENDIAN);
		var batch = new Win32RawMouseParser.BatchResult();
		for (int hz : new int[]{1000, 2000, 4000, 8000}) {
			for (int fps : new int[]{240, 1800}) {
				var single = new RawMouseResampler();
				var grouped = new RawMouseResampler();
				int sent = 0;
				long period = 1_000_000_000L / hz;
				long totalX = 0, totalY = 0;
				double x = 0, y = 0;
				for (int frame = 1; frame <= fps; frame++) {
					long deadline = Math.round(frame * 1e9 / fps);
					long now = deadline + (fps == 240 && frame % 12 == 0 ? 350_000 : 0);
					while ((sent + 1) * period <= now) {
						int maxBatch = sent < 3 ? 1 : 1 + sent % 37;
						int offset = 0, count = 0;
						while (count < maxBatch && (sent + 1) * period <= now) {
							int dx = 1 + sent % 9, dy = -1 - sent % 5;
							offset = putMouseRecord(buffer, offset, 48, 0, dx, dy);
							count++;
							totalX += dx;
							totalY += dy;
							single.add(dx, dy, 1, ++sent * period);
						}
						Win32RawMouseParser.parseBuffer(buffer, offset, count, batch);
						grouped.add(batch, sent * period);
					}
					long target = fps == 240 ? deadline + 800_000 : 0;
					single.sample(now, target);
					grouped.sample(now, target);
					assertEquals(single.dx(), grouped.dx(), 1e-8);
					assertEquals(single.dy(), grouped.dy(), 1e-8);
					x += grouped.dx();
					y += grouped.dy();
					assertTrue(x <= totalX + 1e-8 && y >= totalY - 1e-8);
				}
				grouped.sample(1_002_000_000L);
				assertEquals(totalX, x + grouped.dx(), 1e-8);
				assertEquals(totalY, y + grouped.dy(), 1e-8);
			}
		}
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
		Win32RawMouseParser.parseBuffer(buf, off, 4, out, false);
		assertEquals(0, out.motionCount());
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
