package com.ephemera.core.diagnostics;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class FrameRecorderTest {
	private static final long MS = 1_000_000L;
	private long time = MS;

	/** One frame: some ticking, drawing with terrain inside, then waiting. */
	private void frame(FrameRecorder r, long tick, long terrain, long wait, String waiting) {
		r.enter("tick", time);
		r.exit(time += tick * MS);
		r.enter("render", time);
		r.enter("terrain", time);
		r.exit(time += terrain * MS);
		r.exit(time += MS);
		r.enter(waiting, time);
		r.exit(time += wait * MS);
	}

	private FrameRecorder play(int frames, String waiting, long wait) {
		FrameRecorder r = new FrameRecorder();
		r.frame(time, true, 0);
		for (int i = 0; i < frames; i++) {
			frame(r, i == 50 ? 40 : 1, 5, wait, waiting);
			if (r.frame(time, true, i >= 50 ? 1 : 0)) r.second("x" + i);
		}
		return r;
	}

	@Test
	void splitsFramesAndFindsTheSlowOne() {
		FrameRecorder r = play(200, "swapBuffers", 1);
		assertEquals(200, r.frames());
		assertEquals(8.1, r.percentile(0.5), 0.01);
		StringBuilder out = new StringBuilder();
		r.report(out, "extra", true);
		String text = out.toString();
		assertTrue(text.contains("worst 47.0"), text);
		assertTrue(text.contains("cleanup: 1"), text);
		assertTrue(text.contains("47.0 ms at 0.4 s, with a Java memory cleanup\n  40.0 ms tick (usually 1.00)"), text);
		assertTrue(text.contains("    5.00  61.0%     5.00     1.0      terrain"), text);
		assertTrue(text.contains("x"), "one row per second");
		assertEquals("the processor", r.limit(true));
	}

	@Test
	void menusAndPausesDoNotCount() {
		FrameRecorder r = new FrameRecorder();
		r.frame(time, true, 0);
		frame(r, 1, 1, 1, "swapBuffers");
		r.frame(time, false, 0);
		time += 3000 * MS;
		r.frame(time, true, 0);
		assertEquals(0, r.frames(), "neither the frame that opened the menu nor the menu");
		frame(r, 1, 1, 1, "swapBuffers");
		r.frame(time, true, 0);
		assertEquals(1, r.frames());
	}

	@Test
	void namesWhatHoldsTheFrameRateBack() {
		assertEquals("the FPS limit", play(100, "frameLimiter", 9).limit(true));
		FrameRecorder graphics = play(100, "swapBuffers", 9);
		assertEquals("the graphics card or VSync", graphics.limit(true), "without timings of the card");
		graphics.gpu(15 * MS, 8 * MS);
		assertEquals("the graphics card", graphics.limit(true));
		FrameRecorder screen = play(100, "swapBuffers", 9);
		screen.gpu(3 * MS, 0);
		assertEquals("VSync, or waiting for the screen", screen.limit(true));
		assertEquals("the graphics card or its driver", screen.limit(false));
	}

	@Test
	void countsEachWaitOnceAndAsWhatItIs() {
		FrameRecorder r = new FrameRecorder();
		r.frame(time, true, 0);
		for (int i = 0; i < 20; i++) {
			r.enter("tick", time);
			r.exit(time += 8 * MS);
			r.enter("swapBuffers", time);
			r.enter(FrameRecorder.LIMITER, time);
			r.exit(time += MS / 2);
			r.enter(FrameRecorder.WAIT, time);
			r.exit(time += 3 * MS / 2);
			r.exit(time);
			r.frame(time, true, 0);
		}
		assertEquals("the processor", r.limit(false), "15% of waiting, not 30%");
		r.gpu(9 * MS, -1);
		assertEquals("the graphics card", r.limit(false), "Vulkan does not tell how late it was");
	}

	@Test
	void survivesTooManyAndUnbalancedSections() {
		FrameRecorder r = new FrameRecorder();
		r.frame(time, true, 0);
		for (int i = 0; i < 2000; i++) {
			r.enter("s" + i, time);
			r.exit(++time);
		}
		for (int i = 0; i < 100; i++) r.enter("deep", time);
		for (int i = 0; i < 120; i++) r.exit(++time);
		r.enter("open", time);
		r.frame(time += MS, true, 0);
		r.enter("fine", time);
		r.exit(time += MS);
		r.frame(time, true, 0);
		StringBuilder out = new StringBuilder();
		r.report(out, "", true);
		assertEquals(2, r.frames());
		new FrameRecorder().report(out, "", false);
	}
}
