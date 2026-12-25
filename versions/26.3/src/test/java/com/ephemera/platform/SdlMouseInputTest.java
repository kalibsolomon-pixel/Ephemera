package com.ephemera.platform;

import com.ephemera.core.diagnostics.InputTiming;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.sdl.SDL_Event;
import org.lwjgl.system.MemoryStack;

import static org.junit.jupiter.api.Assertions.*;
import static org.lwjgl.sdl.SDLEvents.SDL_EVENT_KEY_DOWN;

final class SdlMouseInputTest {
	@AfterEach
	void reset() {
		SdlMouseInput.reset();
		SdlMouseInput.late = false;
	}

	private static void dispatch(SDL_Event event, long ns, int device, double dx) {
		event.motion().timestamp(ns).which(device);
		SdlMouseInput.begin(event);
		SdlMouseInput.accept(dx, -dx / 2);
		SdlMouseInput.end();
	}

	@Test
	void directAimObservesOnlyAcceptedMotionAndUsesLatestEventOnce() {
		var timing = new InputTiming();
		assertNull(SdlMouseInput.sample(false, timing, 0, 0));
		try (var stack = MemoryStack.stackPush()) {
			var event = SDL_Event.calloc(stack);
			dispatch(event, 1_000_000, 1, 0.25);
			SdlMouseInput.late = true;
			dispatch(event, 2_000_000, 1, 0.125);
			SdlMouseInput.late = false;
			event.motion().timestamp(2_200_000);
			SdlMouseInput.begin(event);
			SdlMouseInput.end(); // Vanilla ignored this event.
			assertNull(SdlMouseInput.sample(false, timing, 2_250_000, 0));
			assertNull(SdlMouseInput.sample(false, timing, 3_250_000, 0));
			var stats = timing.snapshot();
			assertEquals(1, stats.motionFrames());
			assertEquals(1, stats.lateFrames());
			assertEquals(0.25, stats.mouseAgeMs());
		}
	}

	@Test
	void fractionalMotionIsConservedThroughDeviceChangeAndClearedOnRelease() {
		try (var stack = MemoryStack.stackPush()) {
			var event = SDL_Event.calloc(stack);
			SdlMouseInput.sample(true, null, 0, 0);
			for (int i = 1; i <= 32; i++) dispatch(event, i * 1_000_000L, 1, 0.375);
			var sample = SdlMouseInput.sample(true, null, 32_500_000L, 0);
			double held = -sample.correctionX();
			assertEquals(0.1875, held, 1e-9);
			assertEquals(held / 2, sample.correctionY(), 1e-9);
			dispatch(event, 33_000_000, 2, 0.75);
			assertEquals(held, SdlMouseInput.sample(true, null, 33_050_000, 0).correctionX(), 1e-9);
			for (int i = 34; i <= 64; i++) dispatch(event, i * 1_000_000L, 2, 0.5);
			assertTrue(SdlMouseInput.sample(true, null, 64_500_000, 0).correctionX() < 0);
			SdlMouseInput.reset();
			assertEquals(0, SdlMouseInput.sample(true, null, 65_000_000, 0).correctionX());
		}
	}

	@Test
	void clickKeepsTheReportClockButADeviceChangeRequiresFreshSamples() {
		try (var stack = MemoryStack.stackPush()) {
			var event = SDL_Event.calloc(stack);
			SdlMouseInput.sample(true, null, 0, 0);
			for (int i = 1; i <= 20; i++) dispatch(event, i * 125_000L, 1, 1);
			SdlMouseInput.interruptTurn();
			assertEquals(0, SdlMouseInput.sample(true, null, 2_510_000, 0).correctionX());
			dispatch(event, 2_625_000, 1, 1);
			assertEquals(0, SdlMouseInput.sample(true, null, 2_630_000, 0).correctionX());
			// Click keeps the report clock, so report 2 enters the soft 3-report ramp (1/3 * 0.5).
			dispatch(event, 2_750_000, 1, 1);
			assertEquals(-1.0 / 6.0, SdlMouseInput.sample(true, null, 2_812_500, 0).correctionX(), 1e-9);
			// Two more steady reports complete the ramp to full 0.5 hold (delta = +1/6 - 0.5 = -1/3).
			dispatch(event, 2_875_000, 1, 1);
			dispatch(event, 3_000_000, 1, 1);
			assertEquals(-1.0 / 3.0, SdlMouseInput.sample(true, null, 3_062_500, 0).correctionX(), 1e-9);
			// Switching devices resets the cadence clock and releases the full 0.5 held motion.
			dispatch(event, 3_125_000, 2, 1);
			dispatch(event, 3_250_000, 2, 1);
			assertEquals(0.5, SdlMouseInput.sample(true, null, 3_312_500, 0).correctionX(), 1e-9);
		}
	}

	@Test
	void invalidTimeAndLiveDisableReleaseHeldMotionOnlyOnce() {
		try (var stack = MemoryStack.stackPush()) {
			var event = SDL_Event.calloc(stack);
			SdlMouseInput.sample(true, null, 0, 0);
			for (int i = 1; i <= 20; i++) dispatch(event, i * 1_000_000L, 1, 0.5);
			assertEquals(-0.25, SdlMouseInput.sample(true, null, 20_500_000, 0).correctionX());
			dispatch(event, 22_000_000, 1, 0.5);
			assertEquals(0.25, SdlMouseInput.sample(true, null, 21_500_000, 0).correctionX());
			for (int i = 22; i <= 26; i++) dispatch(event, i * 1_000_000L, 1, 0.5);
			assertEquals(0, SdlMouseInput.sample(true, null, 26_500_000, 0).correctionX());
			for (int i = 27; i <= 40; i++) dispatch(event, i * 1_000_000L, 1, 0.5);
			assertEquals(-0.25, SdlMouseInput.sample(true, null, 40_500_000, 0).correctionX());
			assertEquals(0.25, SdlMouseInput.sample(false, null, 40_700_000, 0).correctionX());
			assertNull(SdlMouseInput.sample(false, null, 40_800_000, 0));
		}
	}

	@Test
	void nearOneKhzSpacingStaysSmoothButNeverExtendsTheHoldWindow() {
		try (var stack = MemoryStack.stackPush()) {
			var event = SDL_Event.calloc(stack);
			SdlMouseInput.sample(true, null, 0, 0);
			for (int i = 1; i <= 20; i++) dispatch(event, i * 1_020_000L, 1, 1);
			assertEquals(-0.5, SdlMouseInput.sample(true, null, 20_900_000, 0).correctionX());
			assertEquals(0.5, SdlMouseInput.sample(true, null, 21_400_000, 0).correctionX());
			for (int i = 1; i <= 20; i++) dispatch(event, 20_400_000L + i * 2_000_000L, 1, 1);
			assertEquals(0, SdlMouseInput.sample(true, null, 60_420_000, 0).correctionX());
		}
	}

	@Test
	void steadyTurnsTrackFrameSpacingAcrossReportRatesWithoutPredictingTravel() {
		try (var stack = MemoryStack.stackPush()) {
			var event = SDL_Event.calloc(stack);
			for (int hz : new int[]{1000, 2000, 4000, 8000}) {
				SdlMouseInput.reset();
				SdlMouseInput.sample(true, null, 0, 0);
				long period = 1_000_000_000L / hz;
				long next = period;
				double total = 0, sent = 0;
				for (int frame = 1; frame <= 240; frame++) {
					long now = Math.round(frame * 1e9 / 240);
					double raw = 0;
					while (next <= now) {
						dispatch(event, next, 1, 0.125);
						next += period;
						sent += 0.125;
						raw += 0.125;
					}
					// The pacer clock has a different epoch from the SDL event timestamps.
					var sample = SdlMouseInput.sample(true, null, now, now + 50_000_000_000L);
					double applied = raw + sample.correctionX();
					assertEquals(-0.5 * sample.correctionX(), sample.correctionY(), 1e-9);
					total += applied;
					assertTrue(total <= sent + 1e-9);
					if (frame > 30) assertEquals(0.125 * hz / 240, applied, 0.00001, "Hz " + hz);
				}
				total += SdlMouseInput.sample(true, null, next + 1_000_000, 0).correctionX();
				assertEquals(sent, total, 1e-9);
			}
		}
	}

	@Test
	void keyRepeatsPreserveEvenStepsAndRealPressesFlush() {
		try (var stack = MemoryStack.stackPush()) {
			var event = SDL_Event.calloc(stack);
			var key = SDL_Event.calloc(stack).type(SDL_EVENT_KEY_DOWN);
			key.key().repeat(true);
			SdlMouseInput.sample(true, null, 0, 0);
			for (int i = 1; i <= 20; i++) dispatch(event, i * 1_000_000L, 1, 1);
			assertEquals(-0.75, SdlMouseInput.sample(true, null, 20_250_000, 0).correctionX());
			for (int i = 21; i <= 28; i++) {
				dispatch(event, i * 1_000_000L, 1, 1);
				if (i == 24) SdlMouseInput.inputBoundary(key);
				if (i % 4 == 0) assertEquals(0, SdlMouseInput.sample(true, null, i * 1_000_000L + 250_000, 0).correctionX());
			}
			key.key().repeat(false);
			SdlMouseInput.inputBoundary(key);
			assertEquals(0.75, SdlMouseInput.sample(true, null, 28_500_000, 0).correctionX());
		}
	}

	@Test
	void grabbedOverlayReleasesBothAxesExactlyOnce() {
		try (var stack = MemoryStack.stackPush()) {
			var event = SDL_Event.calloc(stack);
			SdlMouseInput.sample(true, null, 0, 0);
			for (int i = 1; i <= 20; i++) dispatch(event, i * 1_000_000L, 1, 1);
			assertEquals(-0.75, SdlMouseInput.sample(true, null, 20_250_000, 0).correctionX());
			var release = SdlMouseInput.releaseRemainder();
			assertEquals(0.75, release.correctionX());
			assertEquals(-0.375, release.correctionY());
			assertNull(SdlMouseInput.releaseRemainder());
			assertEquals(0, SdlMouseInput.sample(true, null, 20_500_000, 0).correctionX());
		}
	}

	@Test
	void burstsAndRateChangesNeverStackReportsOrLoseMotion() {
		try (var stack = MemoryStack.stackPush()) {
			var event = SDL_Event.calloc(stack);
			for (long[] gaps : new long[][]{
					{2_800_000, 100_000, 100_000}, {2_600_000, 200_000, 200_000},
					{125_000}, {500_000}, {750_000, 1_250_000}, {300_000, 1_700_000},
					{0, 1_000_000}, {1_000_000, 1_000_000, 1_000_000, 2_000_000}}) {
				SdlMouseInput.reset();
				SdlMouseInput.sample(true, null, 0, 0);
				long t = 0;
				for (int i = 1; i <= 20; i++) dispatch(event, t += 1_000_000, 1, 1);
				double held = -SdlMouseInput.sample(true, null, t, 0).correctionX();
				assertEquals(1, held);
				for (int i = 0; i < 48; i++) {
					t += gaps[i % gaps.length];
					dispatch(event, t, 1, 1);
					var step = SdlMouseInput.sample(true, null, t + 50_000, 0);
					assertEquals(-step.correctionX() / 2, step.correctionY(), 1e-9);
					held -= step.correctionX();
					assertTrue(held >= -1e-9 && held <= 1.000000001,
						"gap " + gaps[0] + ", event " + i + ", held " + held);
				}
				assertEquals(held, SdlMouseInput.sample(true, null, t + 1_000_000, 0).correctionX(), 1e-9);
			}
		}
	}

	@Test
	void unreliableTimesAndSparseReportsKeepDirectResponse() {
		try (var stack = MemoryStack.stackPush()) {
			var event = SDL_Event.calloc(stack);
			SdlMouseInput.sample(true, null, 0, 0);
			for (long time : new long[]{0, 1_000_000, 3_000_000, 3_000_000, 2_000_000, 7_000_000}) {
				dispatch(event, time, 1, 1.5);
				assertEquals(0, SdlMouseInput.sample(true, null, time + 50_000, 0).correctionX());
			}
		}
	}
}
