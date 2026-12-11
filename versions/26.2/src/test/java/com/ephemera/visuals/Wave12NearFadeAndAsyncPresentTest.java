package com.ephemera.visuals;

import com.ephemera.render.backend.VulkanAsyncPresenter;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class Wave12NearFadeAndAsyncPresentTest {
	@Test
	void nearFadePatchAppliesWheneverExternalShaderPackIsInactive() {
		assertTrue(ShaderPatchService.nearFadePatchEnabled(false));
		assertFalse(ShaderPatchService.nearFadePatchEnabled(true));
	}

	@Test
	void asyncPresentWorkerParkingRespectsBaseSpinAndBoundedStage2Hold() {
		long t0 = 1_000_000_000L;
		long baseSpin = 80_000L;
		// Within base spin window -> never park.
		assertFalse(VulkanAsyncPresenter.shouldParkWorker(t0 + 40_000L, t0, baseSpin, 0L));
		// Past base spin with no hold -> park.
		assertTrue(VulkanAsyncPresenter.shouldParkWorker(t0 + 80_000L, t0, baseSpin, 0L));
		// Past base spin, active Stage 2 hold 300 us ahead -> stay awake.
		assertFalse(VulkanAsyncPresenter.shouldParkWorker(t0 + 100_000L, t0, baseSpin, t0 + 400_000L));
		// Hold expired -> park.
		assertTrue(VulkanAsyncPresenter.shouldParkWorker(t0 + 400_000L, t0, baseSpin, t0 + 400_000L));
		// Unbounded/bogus hold (> 5 ms ahead) -> park safely instead of spinning forever.
		assertTrue(VulkanAsyncPresenter.shouldParkWorker(t0 + 100_000L, t0, baseSpin, t0 + 20_000_000L));
	}
}
