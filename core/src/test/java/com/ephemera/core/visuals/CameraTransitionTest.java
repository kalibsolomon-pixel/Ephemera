package com.ephemera.core.visuals;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class CameraTransitionTest {
	private static final float STANDING = 1.62f;
	private static final float CROUCH = 1.27f;

	@Test
	void crouchTwoMillisecondsAfterTickIsIndependentOfPreviousFrame() {
		float expected = (float) (CROUCH + (STANDING - CROUCH) * Math.pow(0.5, 2.0 / 50));
		for (int previousMs : new int[]{48, 35}) {
			var camera = new CameraTransition();
			camera.sample(1, 0, previousMs / 50f, STANDING, false);
			float actual = camera.sample(1, 1, 2 / 50f, CROUCH, false);
			assertEquals(expected, actual, 1e-6f);
		}
	}

	@Test
	void matchesVanillaTickBoundariesAcrossRefreshRates() {
		for (int fps : new int[]{60, 240, 1000, 4000}) {
			checkPath(STANDING, CROUCH, fps);
			checkPath(STANDING, 0.4f, fps);
			checkPath(1.0f, 1.15f, fps);
			checkPath(1.0f, 0.1f, fps);
		}
	}

	private static void checkPath(float from, float to, int fps) {
		var camera = new CameraTransition();
		float previous = camera.sample(1, 0, .99f, from, false);
		for (int i = 0; i <= fps * 2; i++) {
			double ticks = i * 20.0 / fps;
			int whole = (int) ticks;
			float next = camera.sample(1, 1 + whole, (float) (ticks - whole), to, false);
			assertEquals(to + ((double) from - to) * Math.pow(0.5, ticks), next, Math.ulp(next));
			assertTrue(next >= Math.min(previous, to) && next <= Math.max(previous, to));
			previous = next;
		}
		assertEquals(to, previous);
	}

	@Test
	void reversalCompletesOldPoseUpToBoundaryAndRespectsSkippedFrames() {
		var camera = new CameraTransition();
		camera.sample(1, 0, .75f, STANDING, false);
		camera.sample(1, 1, .20f, CROUCH, false);
		float atBoundary = CROUCH + (STANDING - CROUCH) * .25f;
		assertEquals(atBoundary, camera.sample(1, 3, 0f, STANDING, false), 1e-6f);
		assertEquals((atBoundary + STANDING) / 2, camera.sample(1, 4, 0f, STANDING, false), 1e-6f);
	}

	@Test
	void midTickChangeAndRepeatedPassesDoNotMoveTheSameFrameTwice() {
		var camera = new CameraTransition();
		camera.sample(1, 0, 0, 1f, false);
		assertEquals(1f, camera.sample(1, 0, .5f, .1f, false));
		float zoom = camera.sample(1, 0, .75f, .1f, false);
		assertEquals(zoom, camera.sample(1, 0, .75f, .1f, false));
		assertEquals(zoom, camera.sample(1, 0, .99f, .1f, true));
		assertEquals(zoom, camera.sample(1, 0, Float.NaN, .1f, false));
		assertEquals(zoom, camera.sample(1, 0, .9f, Float.NaN, false));
		assertEquals(.55f, camera.sample(1, 1, .5f, .1f, false), 1e-6f);
	}

	@Test
	void entityChangeTimeReversalAndReenablingDiscardOldMotion() {
		var camera = new CameraTransition();
		camera.sample(1, 15, .1f, STANDING, false);
		assertEquals(CROUCH, camera.sample(2, 15, .2f, CROUCH, false));
		assertEquals(STANDING, camera.sample(2, 6, .3f, STANDING, false));
		camera.reset();
		assertEquals(CROUCH, camera.sample(2, 7, .4f, CROUCH, false));
	}

	@Test
	void enforcesVanillaFovRange() {
		assertEquals(0.1f, CameraTransition.clampFov(0.01f));
		assertEquals(1.5f, CameraTransition.clampFov(3.0f));
		assertEquals(1.0f, CameraTransition.clampFov(Float.NaN));
	}
}
