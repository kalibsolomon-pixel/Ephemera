package com.ephemera.render.culling;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class WavePEntityOcclusionFrameIdTest {

	@Test
	void endFrameDoesNotAdvanceExtractFrameId() {
		long before = EntityOcclusionManager.currentFrameId();
		EntityOcclusionManager.endFrame(42);
		assertEquals(before, EntityOcclusionManager.currentFrameId(),
			"endFrame() must not increment currentFrameId() or HeldWorldLightTracker.syncForUniform() will double-sample every frame");
	}
}
