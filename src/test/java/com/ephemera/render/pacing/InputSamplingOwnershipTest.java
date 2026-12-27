package com.ephemera.render.pacing;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Verifies effective runtime ownership for {@code ephemera:frame_pacer.ownsInputSampling} and the
 * {@code onExternalInputConsumed} handshake across GLFW buffered raw mouse, SDL3 resampling,
 * frame-pacer Stage 1 / late-mouse hooks, unsupported platforms, registration failure, Ixeris
 * stand-down, disabled pacing, smooth camera, slow {@code >= 500 us} tick frames with mid-tick OS
 * mouse arrival, and focus transitions — asserting at most one movement application per frame and
 * 100% conserved deltas.
 */
class InputSamplingOwnershipTest {

	@AfterEach
	void resetExternalConsumedFlag() {
		EphemeraPacerRuntime.consumeExternalInputConsumedThisFrame();
	}

	@Test
	void claimsOwnershipOnlyWhenAnEphemeraInputPathIsActuallyActive() {
		// 1. Active Win32 buffered raw mouse on Windows (GLFW) -> Ephemera owns input sampling.
		assertTrue(EphemeraPacerRuntime.evaluateInputSamplingOwnership(
			true, false, true, true, true, true, false, false, false));

		// 2. Raw input OFF, buffered input OFF, registration failure, unsupported OS, or Ixeris
		// stand-down while uncapped -> Ephemera must NOT claim ownership so Aurora keeps fallback.
		assertFalse(EphemeraPacerRuntime.evaluateInputSamplingOwnership(
			false, false, true, true, true, true, false, false, false));

		// 3. SDL3 mouse resampling active (26.3+ on Windows, SdlMouseInputMixin applied, no Ixeris).
		assertTrue(EphemeraPacerRuntime.evaluateInputSamplingOwnership(
			false, true, true, true, true, true, false, false, false));

		// 4. SDL3 resampling OFF (or yielded to Ixeris) while uncapped -> Aurora keeps fallback.
		assertFalse(EphemeraPacerRuntime.evaluateInputSamplingOwnership(
			false, false, true, true, true, true, false, false, false));

		// 5. Enabled & applied frame pacer actively pacing Stage 1 (capped FPS, even when Aurora
		// did not register auroraLimits) -> Ephemera owns input sampling so pre/post-sleep motion
		// is never split across two player.turn() calls.
		assertTrue(EphemeraPacerRuntime.evaluateInputSamplingOwnership(
			false, false, true, true, true, true, false, true, false));
		assertTrue(EphemeraPacerRuntime.evaluateInputSamplingOwnership(
			false, false, true, true, true, false, false, true, false));
		assertTrue(EphemeraPacerRuntime.evaluateInputSamplingOwnership(
			false, false, true, true, false, true, false, true, false));

		// 6. Capped FPS with Stage 1 pacing DISABLED (framePacerEnabled=false) -> Aurora keeps fallback.
		assertFalse(EphemeraPacerRuntime.evaluateInputSamplingOwnership(
			false, false, true, false, true, true, false, true, false));

		// 7. Capped FPS when MinecraftFramePacingMixin did NOT apply -> Aurora keeps fallback.
		assertFalse(EphemeraPacerRuntime.evaluateInputSamplingOwnership(
			false, false, false, true, true, true, false, true, false));

		// 8. External Aurora pacer owns the blocking wait -> Ephemera yields unless raw/SDL owns mouse.
		assertFalse(EphemeraPacerRuntime.evaluateInputSamplingOwnership(
			false, false, true, true, true, true, true, true, true));
		assertTrue(EphemeraPacerRuntime.evaluateInputSamplingOwnership(
			true, false, true, true, true, true, true, false, false));

		// 9. Late-mouse deferral (e.g. synchronous FIFO_LATEST_READY) with low-latency pacing enabled.
		assertTrue(EphemeraPacerRuntime.evaluateInputSamplingOwnership(
			false, false, true, true, true, true, false, false, true));
		assertFalse(EphemeraPacerRuntime.evaluateInputSamplingOwnership(
			false, false, true, true, false, true, false, false, true));

		// 10. Non-low-latency post-swap fallback (no prePresent hook and lowLatency=false) does not sleep at head.
		assertFalse(EphemeraPacerRuntime.evaluateInputSamplingOwnership(
			false, false, true, true, false, false, false, true, false));
	}

	@Test
	void externalMotionDoesNotSkipAnEligibleTickPacingStep() throws ReflectiveOperationException {
		var runtime = EphemeraPacerRuntime.class;
		var tick = runtime.getDeclaredField("frameHadGameTick");
		var wait = runtime.getDeclaredField("inputWaitNs");
		var reflex = runtime.getDeclaredField("nativeReflexPacedFrame");
		tick.setAccessible(true);
		wait.setAccessible(true);
		reflex.setAccessible(true);
		boolean oldTick = tick.getBoolean(null);
		long oldWait = wait.getLong(null);
		boolean oldReflex = reflex.getBoolean(null);
		try {
			EphemeraPacerRuntime.onGameTickRan();
			EphemeraPacerRuntime.onExternalInputConsumed();
			// The unarmed pacer returns zero without sleeping. Only a call to paceBufferedTick
			// replaces the sentinel, so a skipped pacing step cannot pass as a zero-length wait.
			wait.setLong(null, -1L);
			reflex.setBoolean(null, true);
			assertFalse(EphemeraPacerRuntime.prepareLateMouse(true, true));
			assertEquals(-1L, wait.getLong(null));
			reflex.setBoolean(null, false);
			assertFalse(EphemeraPacerRuntime.prepareLateMouse(false, true));
			assertFalse(EphemeraPacerRuntime.prepareLateMouse(true, false));
			assertEquals(-1L, wait.getLong(null));
			assertFalse(EphemeraPacerRuntime.prepareLateMouse(true, true));
			assertEquals(0L, wait.getLong(null));
			assertTrue(EphemeraPacerRuntime.isExternalInputConsumedThisFrame());
		} finally {
			tick.setBoolean(null, oldTick);
			wait.setLong(null, oldWait);
			reflex.setBoolean(null, oldReflex);
		}
	}

	@Test
	void lateMouseYieldsForExactlyTheFrameWhoseMotionWasConsumed() {
		for (boolean pacedInput : new boolean[] {false, true}) {
			assertFalse(EphemeraPacerRuntime.prepareLateMouse(false, pacedInput));
			assertTrue(EphemeraPacerRuntime.prepareLateMouse(true, pacedInput));
			EphemeraPacerRuntime.onExternalInputConsumed();
			assertFalse(EphemeraPacerRuntime.prepareLateMouse(true, pacedInput));
			assertTrue(EphemeraPacerRuntime.isExternalInputConsumedThisFrame());
			EphemeraPacerRuntime.beforeMouseMovement(null);
			assertFalse(EphemeraPacerRuntime.isExternalInputConsumedThisFrame());
			assertTrue(EphemeraPacerRuntime.prepareLateMouse(true, pacedInput));
		}
	}

	/**
	 * Models the complete frame sequence including pre-frame OS poll, Aurora's {@code runTick} HEAD
	 * decoupled-input drain + {@link EphemeraPacerRuntime#onExternalInputConsumed()}, Ephemera's
	 * {@code beforeSingleTick} and {@code beforeMouseMovement} mid-frame re-poll hooks on slow
	 * {@code >= 500 us} tick frames with fresh OS mouse motion arriving between phases, and
	 * vanilla/Ephemera's {@code handleAccumulatedMovement()}. Asserts at most one {@code player.turn}
	 * application per frame and 100% conserved deltas across every scenario and transition.
	 */
	@Test
	void simulatedAuroraAndEphemeraFrameSequencePreventsDoubleTurnOnSlowTickFrames() {
		record Scenario(
			String name,
			boolean supportedOs,
			boolean ixerisLoaded,
			boolean sdlBackend,
			boolean rawInputOpt,
			boolean bufferedConfig,
			boolean registrationFailed,
			boolean resamplingConfig,
			boolean pacerEnabled,
			boolean cappedStage1,
			boolean smoothCamera,
			boolean expectEphemeraOwns
		) {}

		Scenario[] scenarios = {
			new Scenario("win_glfw_raw_on_buffered_on", true, false, false, true, true, false, true, true, false, false, true),
			new Scenario("win_glfw_raw_off", true, false, false, false, true, false, true, true, false, false, false),
			new Scenario("win_glfw_buffered_off", true, false, false, true, false, false, true, true, false, false, false),
			new Scenario("win_glfw_registration_failed", true, false, false, true, true, true, true, true, false, false, false),
			new Scenario("linux_unsupported_os", false, false, false, true, true, false, true, true, false, false, false),
			new Scenario("win_sdl_resampling_on", true, false, true, false, false, false, true, true, false, false, true),
			new Scenario("win_sdl_resampling_off", true, false, true, false, false, false, false, true, false, false, false),
			new Scenario("ixeris_glfw_stand_down", true, true, false, true, true, false, true, true, false, false, false),
			new Scenario("ixeris_sdl_stand_down", true, true, true, false, false, false, true, true, false, false, false),
			new Scenario("capped_pacing_enabled", false, false, false, false, false, false, false, true, true, false, true),
			new Scenario("capped_pacing_disabled", false, false, false, false, false, false, false, false, true, false, false),
			new Scenario("smooth_camera_with_aurora_fallback", false, false, false, false, false, false, false, true, false, true, false)
		};

		for (Scenario s : scenarios) {
			EphemeraPacerRuntime.consumeExternalInputConsumedThisFrame();
			boolean supported = s.supportedOs && !s.ixerisLoaded && !s.registrationFailed;
			boolean bufferedOwned = !s.sdlBackend && supported && s.bufferedConfig && s.rawInputOpt;
			boolean sdlOwned = s.sdlBackend && supported && s.resamplingConfig;
			boolean owns = EphemeraPacerRuntime.evaluateInputSamplingOwnership(
				bufferedOwned, sdlOwned, true, s.pacerEnabled, true, true, false, s.cappedStage1, false);
			assertEquals(s.expectEphemeraOwns, owns, "ownership mismatch for " + s.name);

			double deliveredX = 0.0;
			double deliveredY = 0.0;
			double sentX = 0.0;
			double sentY = 0.0;
			double osQueueX = 0.0;
			double osQueueY = 0.0;
			double accumulatedX = 0.0;
			double accumulatedY = 0.0;
			double bufferedPendingX = 0.0;
			double bufferedPendingY = 0.0;

			// Simulate 8 frames:
			//   frame 0: normal active motion frame
			//   frame 1: slow >= 500 us tick frame WITH mid-tick OS mouse motion arriving between HEAD and tick/movement
			//   frame 2: focus lost (unfocused, no active motion)
			//   frame 3: focus returned + slow tick frame with mid-tick OS motion
			//   frame 4: zero initial delta at HEAD, nonzero mid-tick OS motion arriving before movement
			//   frame 5..7: drain and verify deferred OS queue motion arrives cleanly on next frame
			for (int frame = 0; frame < 8; frame++) {
				boolean windowActive = frame != 2;
				boolean grabbed = windowActive;
				boolean frameBufferedOwned = bufferedOwned && windowActive && grabbed;
				boolean frameOwns = EphemeraPacerRuntime.evaluateInputSamplingOwnership(
					frameBufferedOwned, sdlOwned, true, s.pacerEnabled, true, true, false, s.cappedStage1, false);
				boolean isSlowTickFrame = (frame == 1 || frame == 3 || frame == 4);

				// Pre-frame OS input arrival (frame 4 tests zero initial motion at HEAD).
				if (windowActive && frame != 4 && frame < 7) {
					double headX = (frame + 1) * 1.5;
					double headY = -(frame + 1) * 0.75;
					sentX += headX;
					sentY += headY;
					if (frameBufferedOwned) {
						bufferedPendingX += headX;
						bufferedPendingY += headY;
					} else {
						osQueueX += headX;
						osQueueY += headY;
					}
				}

				// Phase 0: Pre-frame RenderSystem.pollEvents() drains OS queue into MouseHandler.
				if (!frameBufferedOwned && (osQueueX != 0.0 || osQueueY != 0.0)) {
					accumulatedX += osQueueX;
					accumulatedY += osQueueY;
					osQueueX = 0.0;
					osQueueY = 0.0;
				}

				int turnCallsThisFrame = 0;

				// Phase 1: Aurora runTick HEAD decoupled input (only when !ownsInputSampling and delta != 0).
				if (windowActive && grabbed && !s.smoothCamera
					&& (accumulatedX != 0.0 || accumulatedY != 0.0)
					&& !frameOwns) {
					deliveredX += accumulatedX;
					deliveredY += accumulatedY;
					accumulatedX = 0.0;
					accumulatedY = 0.0;
					EphemeraPacerRuntime.onExternalInputConsumed();
					turnCallsThisFrame++;
				}

				// Mid-frame OS mouse arrival DURING a slow >= 500 us tick frame (Astra P1 reproduction).
				if (windowActive && isSlowTickFrame) {
					double midX = 2.25;
					double midY = -1.25;
					sentX += midX;
					sentY += midY;
					if (frameBufferedOwned) {
						bufferedPendingX += midX;
						bufferedPendingY += midY;
					} else {
						osQueueX += midX;
						osQueueY += midY;
					}
				}

				// Phase 2: Ephemera beforeSingleTick (gap >= 1 ms -> skips refresh if Aurora consumed HEAD input).
				if (isSlowTickFrame && s.pacerEnabled && windowActive && grabbed
					&& !EphemeraPacerRuntime.isExternalInputConsumedThisFrame()) {
					if (!frameBufferedOwned && (osQueueX != 0.0 || osQueueY != 0.0)) {
						accumulatedX += osQueueX;
						accumulatedY += osQueueY;
						osQueueX = 0.0;
						osQueueY = 0.0;
					}
				}

				// Phase 3: Ephemera beforeMouseMovement (tick >= 500 us -> consumes & honors external flag).
				boolean skipPreMoveRefresh = EphemeraPacerRuntime.consumeExternalInputConsumedThisFrame();
				if (!skipPreMoveRefresh && isSlowTickFrame && !frameBufferedOwned && s.pacerEnabled && windowActive && grabbed) {
					if (osQueueX != 0.0 || osQueueY != 0.0) {
						accumulatedX += osQueueX;
						accumulatedY += osQueueY;
						osQueueX = 0.0;
						osQueueY = 0.0;
					}
				}

				// Phase 4: Ephemera/Vanilla MouseHandler.handleAccumulatedMovement().
				if (frameBufferedOwned && (bufferedPendingX != 0.0 || bufferedPendingY != 0.0)) {
					accumulatedX += bufferedPendingX;
					accumulatedY += bufferedPendingY;
					bufferedPendingX = 0.0;
					bufferedPendingY = 0.0;
				}
				if (windowActive && grabbed && (accumulatedX != 0.0 || accumulatedY != 0.0)) {
					deliveredX += accumulatedX;
					deliveredY += accumulatedY;
					accumulatedX = 0.0;
					accumulatedY = 0.0;
					turnCallsThisFrame++;
				}

				// Phase 5: onRenderFrameEnd defensive clear.
				EphemeraPacerRuntime.consumeExternalInputConsumedThisFrame();

				assertTrue(turnCallsThisFrame <= 1,
					"double player.turn() on frame " + frame + " (slowTick=" + isSlowTickFrame + ") for " + s.name
						+ ": got " + turnCallsThisFrame + " turns");
				if (windowActive && frame < 7 && (frame != 4 || s.pacerEnabled || frameBufferedOwned)) {
					assertEquals(1, turnCallsThisFrame,
						"expected exactly 1 turn on active motion frame " + frame + " for " + s.name);
				}
			}

			assertFalse(EphemeraPacerRuntime.isExternalInputConsumedThisFrame(), "flag must not leak past frame end");
			assertEquals(0.0, osQueueX, 1e-9, "OS queue X must drain cleanly for " + s.name);
			assertEquals(0.0, osQueueY, 1e-9, "OS queue Y must drain cleanly for " + s.name);
			assertEquals(sentX, deliveredX, 1e-9, "X delta not conserved for " + s.name);
			assertEquals(sentY, deliveredY, 1e-9, "Y delta not conserved for " + s.name);
		}
	}
}
