package com.ephemera.core.render;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class Wave3BackendVulkanBarrierRangeTest {
	private static final long HEAP = 0x1000L;
	private static final long OTHER = 0x2000L;

	@Test
	void repeatedReadsPreserveGapsAndRecheckReusedSlots() {
		TransferRangeTracker t = new TransferRangeTracker();
		t.recordRead(OTHER, 0, 8);
		t.recordRead(HEAP, 64, 32);
		t.recordRead(HEAP, 68, 8);
		t.recordRead(HEAP, 80, 32);
		t.recordRead(HEAP, 128, 16);
		assertEquals(3, t.size());
		assertTrue(t.conflicts(HEAP, 111, 1, true));
		assertFalse(t.conflicts(HEAP, 112, 16, true));
		assertFalse(t.conflicts(HEAP, 64, 80, false));

		t.clear();
		t.recordRead(HEAP, 128, 16);
		assertTrue(t.conflicts(HEAP, 128, 16, true));
		t.clear();
		t.recordWrite(HEAP, 128, 16);
		t.recordRead(HEAP, 128, 16);
		assertEquals(2, t.size());
		t.clear();
		t.recordRead(OTHER, 128, 16);
		t.recordRead(OTHER, 192, 16);
		t.recordRead(HEAP, 128, 16);
		assertTrue(t.conflicts(HEAP, 128, 16, true));
	}

	@Test
	void disjointWritesToOneBufferCoalesce() {
		TransferRangeTracker t = new TransferRangeTracker();
		assertFalse(t.pending());
		assertFalse(t.conflicts(HEAP, 0L, 256L, true));
		t.recordWrite(HEAP, 0L, 256L);
		// Adjacent, then far away in the same heap, then another buffer: none needs a barrier.
		assertFalse(t.conflicts(HEAP, 256L, 128L, true));
		t.recordWrite(HEAP, 256L, 128L);
		assertFalse(t.conflicts(HEAP, 1L << 20, 4096L, true));
		t.recordWrite(HEAP, 1L << 20, 4096L);
		assertFalse(t.conflicts(OTHER, 0L, 256L, true));
		t.recordWrite(OTHER, 0L, 256L);
		assertTrue(t.pending());
		// Adjacent writes merge, so the table grows only for truly separate ranges.
		assertEquals(3, t.size());
	}

	@Test
	void overlappingWriteFlushes() {
		TransferRangeTracker t = new TransferRangeTracker();
		t.recordWrite(HEAP, 1024L, 512L);
		assertTrue(t.conflicts(HEAP, 1535L, 16L, true));
		assertTrue(t.conflicts(HEAP, 1000L, 25L, true));
		assertTrue(t.conflicts(HEAP, 0L, TransferRangeTracker.WHOLE, true));
		assertFalse(t.conflicts(HEAP, 1536L, 16L, true));
		assertFalse(t.conflicts(HEAP, 1000L, 24L, true));
		t.clear();
		assertFalse(t.pending());
		assertFalse(t.conflicts(HEAP, 1024L, 512L, true));
	}

	@Test
	void copyReadingWrittenRangeFlushes() {
		TransferRangeTracker t = new TransferRangeTracker();
		t.recordWrite(HEAP, 0L, 4096L);
		// RAW: copy source overlaps the pending upload.
		assertTrue(t.conflicts(HEAP, 2048L, 64L, false));
		// Reading an untouched range does not.
		assertFalse(t.conflicts(HEAP, 4096L, 64L, false));
		t.recordRead(HEAP, 4096L, 64L);
		t.recordWrite(OTHER, 0L, 64L);
		// Reads never conflict with reads.
		assertFalse(t.conflicts(HEAP, 4100L, 8L, false));
		// WAR: overwriting the copy source in the same barrier window must wait for the copy.
		assertTrue(t.conflicts(HEAP, 4100L, 8L, true));
	}

	@Test
	void fullTableFlushesAndRecoversAfterClear() {
		TransferRangeTracker t = new TransferRangeTracker(4);
		for (int i = 0; i < 4; i++) {
			long offset = i * 1024L;
			assertFalse(t.conflicts(HEAP, offset, 16L, true));
			t.recordWrite(HEAP, offset, 16L);
		}
		assertEquals(4, t.capacity());
		assertEquals(t.capacity(), t.size());
		// Disjoint, but nowhere to record it: flush first.
		assertTrue(t.conflicts(HEAP, 1L << 30, 16L, true));
		assertTrue(t.conflicts(OTHER, 0L, 16L, false));
		t.clear();
		assertFalse(t.conflicts(HEAP, 1L << 30, 16L, true));
		t.recordWrite(HEAP, 1L << 30, 16L);
		assertEquals(1, t.size());
	}

	@Test
	void recordingPastCapacityBecomesUntracked() {
		TransferRangeTracker t = new TransferRangeTracker(1);
		t.recordRead(HEAP, 0L, 16L);
		t.recordWrite(OTHER, 0L, 16L);
		assertTrue(t.conflicts(0x3000L, 0L, 16L, true));
		t.clear();
		assertFalse(t.pending());
	}

	@Test
	void untrackedAndUnknownTargetsAlwaysConflict() {
		TransferRangeTracker t = new TransferRangeTracker();
		t.markUntracked();
		assertTrue(t.pending());
		assertEquals(0, t.size());
		assertTrue(t.conflicts(HEAP, 0L, 16L, true));
		assertTrue(t.conflicts(HEAP, 0L, 16L, false));
		t.clear();

		t.recordWrite(0L, 0L, 16L);
		assertTrue(t.pending());
		assertTrue(t.conflicts(HEAP, 4096L, 16L, true));
		t.clear();

		t.recordWrite(HEAP, 0L, 16L);
		assertTrue(t.conflicts(0L, 0L, 16L, true));
		// Nothing pending: even an unknown target needs no barrier.
		t.clear();
		assertFalse(t.conflicts(0L, 0L, 16L, true));
	}

	@Test
	void degenerateLengthsStayConservative() {
		TransferRangeTracker t = new TransferRangeTracker();
		t.recordWrite(HEAP, 100L, 0L);
		assertTrue(t.conflicts(HEAP, 100L, 1L, true));
		t.clear();
		t.recordWrite(HEAP, Long.MAX_VALUE - 8L, 64L);
		assertTrue(t.conflicts(HEAP, Long.MAX_VALUE - 1L, 1L, true));
		assertFalse(t.conflicts(HEAP, 0L, 64L, true));
	}

	@Test
	void graphicsReadTrackerElidesDisjointUniformRingAndCatchesWarConflict() {
		TransferRangeTracker graphicsReads = new TransferRangeTracker();
		// Pass 1 reads slice [0, 256) of a uniform ring (e.g. Aurora multi-pass blur).
		graphicsReads.recordRead(HEAP, 0L, 256L);
		// Writing disjoint slice [256, 512) has no WAR conflict -> skips premature graphics barrier.
		assertFalse(graphicsReads.conflicts(HEAP, 256L, 256L, true));
		// Another pass reads [256, 512); still no conflict on [512, 768).
		graphicsReads.recordRead(HEAP, 256L, 256L);
		assertFalse(graphicsReads.conflicts(HEAP, 512L, 256L, true));
		// Overwriting slice [0, 256) that Pass 1 read IS a WAR hazard -> must flush graphics first.
		assertTrue(graphicsReads.conflicts(HEAP, 0L, 256L, true));
		assertTrue(graphicsReads.conflicts(HEAP, 128L, 256L, true));
		// Whole-buffer read (vertex/index buffer) conflicts with any write to that buffer.
		graphicsReads.recordRead(OTHER, 0L, TransferRangeTracker.WHOLE);
		assertTrue(graphicsReads.conflicts(OTHER, 4096L, 64L, true));
		// Untracked graphics read fails closed for every buffer until clear().
		graphicsReads.markUntracked();
		assertTrue(graphicsReads.conflicts(0x9999L, 0L, 64L, true));
		graphicsReads.clear();
		assertFalse(graphicsReads.conflicts(HEAP, 0L, 256L, true));
	}

	@Test
	void hintsMatchAnUnmergedReferenceAcrossClearsAndCollisions() {
		record Access(long handle, long start, long end, boolean write) {}
		var random = new java.util.Random(0x4B45);
		var tracker = new TransferRangeTracker(128);
		var history = new java.util.ArrayList<Access>();
		for (int window = 0; window < 500; window++) {
			tracker.clear();
			history.clear();
			for (int i = 0; i < 100; i++) {
				long handle = 1 + random.nextInt(i % 3 == 0 ? 48 : 4);
				long start = random.nextInt(32) * 4L;
				long length = random.nextInt(11) * 4L;
				boolean write = random.nextInt(4) == 0;
				long end = start + Math.max(1, length);
				boolean conflict = false;
				for (Access prior : history) {
					if (prior.handle == handle && (write || prior.write) && start < prior.end && prior.start < end) {
						conflict = true;
						break;
					}
				}
				assertEquals(conflict, tracker.conflicts(handle, start, length, write));
				if (write) tracker.recordWrite(handle, start, length);
				else tracker.recordRead(handle, start, length);
				history.add(new Access(handle, start, end, write));
			}
			int before = tracker.size();
			tracker.markUntracked();
			tracker.recordRead(900, 0, 1);
			tracker.recordWrite(901, 0, 1);
			assertEquals(before, tracker.size());
			assertTrue(tracker.conflicts(902, 0, 1, true));
		}
	}
}
