package com.ephemera.platform;

import com.ephemera.core.pacing.EphemeraFramePacer;
import com.ephemera.core.pacing.FrameBudgetPacer;
import com.ephemera.core.pacing.FramePacketBudget;
import com.ephemera.core.platform.RawMouseResampler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.lwjgl.sdl.SDL_Event;
import org.lwjgl.system.MemoryStack;

import static org.junit.jupiter.api.Assertions.*;
import static org.lwjgl.sdl.SDLEvents.*;

/** Replay the same turn through the SDL and 1.12.1 buffered input paths on a single frame clock. */
final class SdlPacedMotionTest {
	private static final class Clock implements EphemeraFramePacer.WaitOps {
		long now = 10_000_000_000L;
		public long nanoTime() { return now; }
		public void parkNanos(long delay) { now += delay; }
		public void onSpinWait() { now += 1_000; }
		public boolean isInterrupted() { return false; }
		public boolean preciseWakeSource() { return true; }
	}

	@AfterEach
	void release() {
		SdlMouseInput.reset();
	}

	@Test
	void steadyPanMatchesBufferedMotionThroughRepeatsTickBurstsAndMissedPresents() {
		try (var stack = MemoryStack.stackPush()) {
			var motion = SDL_Event.calloc(stack).type(SDL_EVENT_MOUSE_MOTION);
			var repeat = SDL_Event.calloc(stack).type(SDL_EVENT_KEY_DOWN);
			repeat.key().repeat(true);
			for (int fps : new int[]{120, 144, 240, 360}) {
				for (int hz : new int[]{1000, 2000, 4000, 8000}) {
					for (int phase = 0; phase < 4; phase++) {
						replay(motion, repeat, fps, hz, phase);
					}
				}
			}
		}
	}

	@Test
	void jitteredBatchTimestampsKeepConstantMotionBoundedAndConserveTravel() {
		try (var stack = MemoryStack.stackPush()) {
			var motion = SDL_Event.calloc(stack).type(SDL_EVENT_MOUSE_MOTION);
			for (int fps : new int[]{144, 240, 360}) {
				for (int hz : new int[]{1000, 2000, 4000, 8000}) {
					for (int jitter : new int[]{100_000, 300_000}) {
						replayBatches(motion, fps, hz, jitter);
					}
				}
			}
		}
	}

	private static void replayBatches(SDL_Event motion, int fps, int hz, int jitter) {
		SdlMouseInput.reset();
		SdlMouseInput.sample(true, null, 0, 0);
		var random = new java.util.Random(17L * hz + fps);
		int batchSize = hz / 1000;
		long start = 0;
		long end = 1_000_000 + random.nextInt(jitter);
		int sent = 0;
		double travel = 0, directError = 0, smoothError = 0;
		for (int frame = 1; frame <= fps * 3; frame++) {
			long now = Math.round(frame * 1e9 / fps);
			int reports = 0;
			while (end <= now) {
				// Simulate reports distributed over the interval between two OS wakes.
				for (int i = 1; i <= batchSize; i++) {
					long timestamp = start + (end - start) * i / batchSize;
					motion.motion().timestamp(timestamp).which(1);
					SdlMouseInput.begin(motion);
					SdlMouseInput.accept(1, 0);
					SdlMouseInput.end();
					reports++;
				}
				sent += batchSize;
				start = end;
				end = (sent / batchSize + 1L) * 1_000_000 + random.nextInt(jitter);
			}
			double step = reports + SdlMouseInput.sample(true, null, now, 0).correctionX();
			travel += step;
			assertTrue(step >= 0 && travel <= sent + 1e-8 && sent - travel <= 1.00000001);
			if (frame > 10) {
				double ideal = (double) hz / fps;
				directError += (reports - ideal) * (reports - ideal);
				smoothError += (step - ideal) * (step - ideal);
			}
		}
		assertEquals(sent, travel + SdlMouseInput.sample(true, null, end + 1_000_000, 0).correctionX(), 1e-8);
		assertTrue(smoothError <= directError, fps + " fps, " + hz + " Hz, jitter " + jitter
			+ ", squared error " + smoothError + " vs " + directError);
	}

	private static void replay(SDL_Event motion, SDL_Event repeat, int fps, int hz, int phase) {
		var clock = new Clock();
		var pacer = new EphemeraFramePacer(clock);
		var budget = new FrameBudgetPacer();
		budget.setActiveOwner(FrameBudgetPacer.PacerOwner.EPHEMERA, fps);
		var buffered = new RawMouseResampler();
		SdlMouseInput.reset();
		SdlMouseInput.sample(true, null, 0, 0);
		long period = 1_000_000_000L / hz;
		long next = clock.now + phase * period / 4;
		long tickAt = clock.now, repeatAt = clock.now + 500_000_000;
		// Start both paths with the same active turn. SDL passes the first eight
		// intervals through while learning cadence, unlike the Win32 reader.
		for (int i = 16; i > 0; i--) {
			long t = next - i * period;
			motion.motion().timestamp(t).which(1);
			SdlMouseInput.begin(motion);
			SdlMouseInput.accept(1, -0.5);
			SdlMouseInput.end();
			buffered.add(2, -1, 1, t);
		}
		buffered.sample(next - period);
		double travel = 16 + SdlMouseInput.sample(true, null, next - period, 0).correctionX();
		assertEquals(buffered.dx() / 2, travel);
		int sent = 16, ticks = 0;
		String mode = fps + " fps, " + hz + " Hz, phase " + phase;
		for (int frame = 0; frame < fps * 3; frame++) {
			long untilTick = Math.max(0, tickAt - clock.now);
			pacer.paceTwoStageHead(fps, true, untilTick, 500, false, true, true);
			long start = clock.now;
			long gameTime = pacer.stableSampleNs(start);
			budget.beginFrameWork(start);
			boolean tick = gameTime >= tickAt;
			long waited = 0;
			if (tick) {
				ticks++;
				tickAt += 50_000_000;
				assertFalse(FramePacketBudget.sliceTickBurst(budget, 1));
				// Alternate expensive and cheap simulations, then sustain a burst.
				clock.now += (ticks < 20 && ticks % 2 == 0 || ticks >= 30 && ticks < 36)
					? 1_650_000 : 350_000;
				waited = pacer.paceBufferedTick(start, 500);
			}
			int reports = 0;
			while (next <= clock.now) {
				motion.motion().timestamp(next).which(1);
				SdlMouseInput.begin(motion);
				SdlMouseInput.accept(1, -0.5);
				SdlMouseInput.end();
				buffered.add(2, -1, 1, next);
				next += period;
				reports++;
			}
			if (clock.now >= repeatAt) {
				SdlMouseInput.inputBoundary(repeat);
				repeatAt += 33_333_333;
			}
			long deadline = pacer.mouseSampleNs();
			if (deadline != 0) assertEquals(gameTime, deadline);
			var sample = SdlMouseInput.sample(true, null, clock.now, deadline);
			buffered.sample(clock.now, deadline);
			double step = reports + sample.correctionX();
			sent += reports;
			travel += step;
			assertTrue(travel <= sent + 1e-8, mode);
			assertEquals(-step / 2, -reports * 0.5 + sample.correctionY(), 1e-8);
			if (frame >= 8) {
				assertTrue(step > 0, mode);
				assertEquals(buffered.dx() / 2, step, 1e-7, mode + ", frame " + frame);
			}
			clock.now += frame < fps ? 650_000 : 950_000;
			budget.endFrameWork(clock.now, waited);
			pacer.observeCpuWork(clock.now - start - waited, tick);
			if (frame == fps * 2) clock.now += 1_000_000_000L / fps;
			pacer.paceTwoStagePrePresent(fps, 500, false);
		}
		assertTrue(ticks >= 58, mode);
		var tail = SdlMouseInput.sample(true, null, next + 1_000_000, 0);
		assertEquals(sent, travel + tail.correctionX(), 1e-8, mode);
	}
}
