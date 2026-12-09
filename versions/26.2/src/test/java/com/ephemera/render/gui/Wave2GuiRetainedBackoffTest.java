package com.ephemera.render.gui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link GuiRetainedFrameCache.Backoff}: screens whose capture always fails (picture-in-picture
 * inventory) must reach the 2 s pause, mostly-static HUDs must never pause, and an expired pause must
 * start a fresh window rather than carry stale misses.
 */
class Wave2GuiRetainedBackoffTest {
	private long now;
	private final GuiRetainedFrameCache.Backoff backoff = new GuiRetainedFrameCache.Backoff(() -> now);

	/** Records {@code frames} misses; returns the 1-based frame that started a pause, or 0. */
	private int missUntilPause(int frames) {
		for (int i = 1; i <= frames; i++) {
			if (backoff.recordMiss()) {
				return i;
			}
		}
		return 0;
	}

	@Test
	void everyFrameMissingPausesAtWindowEnd() {
		assertEquals(GuiRetainedFrameCache.Backoff.WINDOW_FRAMES, missUntilPause(GuiRetainedFrameCache.Backoff.WINDOW_FRAMES),
			"a window of all misses (failed captures) must start a pause on its last frame");
		assertTrue(backoff.isPaused());
		now += GuiRetainedFrameCache.Backoff.PAUSE_NS - 1L;
		assertTrue(backoff.isPaused(), "pause must last the full 2 s");
	}

	@Test
	void pauseExpiresAndStartsAFreshWindow() {
		missUntilPause(GuiRetainedFrameCache.Backoff.WINDOW_FRAMES);
		now += GuiRetainedFrameCache.Backoff.PAUSE_NS;
		assertFalse(backoff.isPaused(), "pause must end after 2 s");
		assertFalse(backoff.isPaused(), "expired pause must stay cleared");
		assertEquals(0, missUntilPause(GuiRetainedFrameCache.Backoff.WINDOW_FRAMES - 1),
			"a fresh window must not pause before it fills");
	}

	@Test
	void mostlyHitWindowNeverPauses() {
		for (int window = 0; window < 8; window++) {
			for (int i = 0; i < GuiRetainedFrameCache.Backoff.MAX_WINDOW_MISSES; i++) {
				assertFalse(backoff.recordMiss());
			}
			for (int i = GuiRetainedFrameCache.Backoff.MAX_WINDOW_MISSES; i < GuiRetainedFrameCache.Backoff.WINDOW_FRAMES; i++) {
				backoff.recordHit();
			}
			assertFalse(backoff.isPaused(), "24 of 32 misses is at the threshold, not above it");
		}
	}

	@Test
	void hitsAndMissesShareOneWindow() {
		for (int i = 0; i < 7; i++) {
			backoff.recordHit();
		}
		assertEquals(GuiRetainedFrameCache.Backoff.WINDOW_FRAMES - 7, missUntilPause(GuiRetainedFrameCache.Backoff.WINDOW_FRAMES),
			"25 misses closing a window that began with 7 hits must pause");
	}

	@Test
	void notPausedInitially() {
		assertFalse(backoff.isPaused());
	}
}
