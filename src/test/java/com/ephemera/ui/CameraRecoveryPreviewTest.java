package com.ephemera.ui;

import com.ephemera.core.visuals.CameraZoomSmoothing;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CameraRecoveryPreviewTest {
	@Test
	void timelineMatchesGameplayAndCanBeReadInEitherDirection() {
		assertEquals(4f, CameraRecoveryPreview.distance(540, true));
		assertEquals(1f, CameraRecoveryPreview.distance(0, true));
		for (int ms : new int[]{60, 200, 40, 450, 60}) {
			float camera = 1f;
			for (int t = 0; t < ms; t += 5) camera = CameraZoomSmoothing.step(camera, 4f, .005f);
			assertEquals(camera, CameraRecoveryPreview.distance(ms, true), 0.00001f);
			assertEquals(4f, CameraRecoveryPreview.distance(ms, false));
		}
	}
}
