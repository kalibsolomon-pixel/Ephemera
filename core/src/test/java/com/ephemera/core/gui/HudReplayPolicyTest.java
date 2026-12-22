package com.ephemera.core.gui;

import org.junit.jupiter.api.Test;

import static com.ephemera.core.gui.HudReplayPolicy.*;
import static org.junit.jupiter.api.Assertions.*;

class HudReplayPolicyTest {
	private final HudReplayPolicy policy = new HudReplayPolicy();

	@Test
	void recordingLastsUntilTheNextTickOrRefresh() {
		assertFalse(policy.mayReplay(0, 0));
		policy.recorded(0, 0, false);
		assertTrue(policy.mayReplay(REFRESH_NS - 1, 0));
		assertFalse(policy.mayReplay(REFRESH_NS, 0));
		assertFalse(policy.mayReplay(1, 1));
		policy.discard();
		assertFalse(policy.mayReplay(1, 0));
	}

	@Test
	void changesOnTicksAndSinglePacketsKeepReplaying() {
		long now = 0;
		for (int tick = 0; tick < 200; tick++) {
			policy.recorded(now += REFRESH_NS, tick, false);
			policy.recorded(now += REFRESH_NS, tick, false);
			policy.recorded(now += REFRESH_NS, tick, true);
			assertFalse(policy.paused(now));
			assertTrue(policy.mayReplay(now, tick));
		}
	}

	@Test
	void oneChangeInEachOfSeveralTicksIsNotAnAnimation() {
		long now = 0;
		for (int tick = 0; tick < 50; tick++) {
			policy.recorded(now += REFRESH_NS, tick, false);
			policy.recorded(now += REFRESH_NS, tick, false);
			assertFalse(policy.paused(now));
		}
	}

	@Test
	void animatedLayerPausesForLongerEachTime() {
		long now = 0;
		long expected = FIRST_PAUSE_NS;
		for (int i = 0; i < 8; i++) {
			policy.recorded(now, 0, false);
			policy.recorded(now += REFRESH_NS, 0, false);
			assertFalse(policy.paused(now));
			policy.recorded(now += REFRESH_NS, 0, false);
			assertTrue(policy.paused(now));
			assertFalse(policy.mayReplay(now, 0));
			assertTrue(policy.paused(now + expected - 1));
			assertFalse(policy.paused(now += expected));
			expected = Math.min(expected * 2, MAX_PAUSE_NS);
		}
		assertEquals(MAX_PAUSE_NS, expected);
	}

	@Test
	void slowFramesAreNotWorthRecording() {
		policy.worthRecording(0);
		assertTrue(policy.worthRecording(REFRESH_NS - 1));
		assertFalse(policy.worthRecording(REFRESH_NS * 2));
		assertTrue(policy.worthRecording(REFRESH_NS * 2 + 1));
	}

	@Test
	void resetEndsAPauseAndItsBackoff() {
		policy.pause(0);
		assertFalse(policy.paused(FIRST_PAUSE_NS));
		policy.pause(FIRST_PAUSE_NS);
		policy.reset();
		assertFalse(policy.paused(FIRST_PAUSE_NS));
		policy.pause(0);
		assertFalse(policy.paused(FIRST_PAUSE_NS));
	}

	@Test
	void steadyLayerIsForgiven() {
		policy.pause(0);
		long now = FIRST_PAUSE_NS;
		assertFalse(policy.paused(now));
		for (int i = 0; i <= STEADY_TO_FORGIVE; i++) policy.recorded(now += REFRESH_NS, 0, true);
		policy.pause(now);
		assertFalse(policy.paused(now + FIRST_PAUSE_NS));
	}

	@Test
	void clockWrapDoesNotExtendARecordingOrPause() {
		long now = Long.MAX_VALUE - 5;
		policy.recorded(now, 0, false);
		assertTrue(policy.mayReplay(now + 10, 0));
		assertFalse(policy.mayReplay(now + REFRESH_NS, 0));
		policy.pause(now);
		assertTrue(policy.paused(now + 10));
		assertFalse(policy.paused(now + FIRST_PAUSE_NS));
	}
}
