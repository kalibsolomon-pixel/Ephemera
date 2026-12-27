package com.ephemera.core.pacing;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class DxgiOwnershipPolicyTest {
	@Test
	void vulkanAutoSelectsDiscreteModernRadeonsOnly() {
		for (String name : new String[]{"AMD Radeon RX 9070 XT", "Radeon(TM) RX 6800", "Radeon RX 7900 XTX"}) {
			for (String prop : new String[]{null, "auto", "AUTO"}) {
				assertTrue(DxgiOwnershipPolicy.vulkanAllowed(prop, 0x1002, true, name));
				assertFalse(DxgiOwnershipPolicy.vulkanAllowed(prop, 0x1002, false, name));
				assertFalse(DxgiOwnershipPolicy.vulkanAllowed(prop, 0x10de, true, name));
			}
			for (String prop : new String[]{"false", "", "invalid"})
				assertFalse(DxgiOwnershipPolicy.vulkanAllowed(prop, 0x1002, true, name));
		}
		for (String name : new String[]{null, "Radeon RX 580", "AMD Radeon 780M", "Radeon RX 5700 XT", "Radeon RX 90700"}) {
			assertFalse(DxgiOwnershipPolicy.vulkanAllowed(null, 0x1002, true, name));
			assertFalse(DxgiOwnershipPolicy.vulkanAllowed("auto", 0x1002, true, name));
		}
		assertTrue(DxgiOwnershipPolicy.vulkanAllowed("true", 0x1002, false, "Radeon"));
		assertFalse(DxgiOwnershipPolicy.vulkanAllowed("true", 0x10de, true, "RTX"));
		assertTrue(DxgiOwnershipPolicy.vulkanAllowed("force", 0x10de, true, "RTX"));
	}
	@Test
	void onlyKnownDiscreteRadeonsOptIntoGlByDefault() {
		for (String renderer : new String[] {"AMD Radeon RX 9070 XT", "Radeon(TM) RX 6800",
				"AMD Radeon RX 7900 XTX", "Radeon RX 7600M XT", "Radeon RX 7900 GRE"}) {
			assertTrue(DxgiOwnershipPolicy.glDefault(null, "ATI Technologies Inc.", renderer), renderer);
			assertFalse(DxgiOwnershipPolicy.glDefault(null, "NVIDIA Corporation", renderer));
			for (String override : new String[] {"", "false", "auto", "true", "force", "unknown"}) {
				assertFalse(DxgiOwnershipPolicy.glDefault(override, "AMD", renderer));
			}
		}
		for (String renderer : new String[] {null, "Radeon RX 580", "AMD Radeon RX 5700 XT",
				"Radeon RX 6900Something", "AMD Radeon 780M Graphics", "AMD Radeon(TM) Graphics",
				"Radeon RX 90700", "AMD Radeon R9 390", "AMD Radeon RX 8900"}) {
			assertFalse(DxgiOwnershipPolicy.glDefault(null, "AMD", renderer));
		}
		assertFalse(DxgiOwnershipPolicy.isRequested(null), "Hardware selection must not force DXGI");
	}

	@Test
	void steadyGpuBoundSwapsAndSuddenSlowdownsCannotTriggerAuto() {
		var trial = new DxgiOwnershipPolicy.GlTrial();
		long now = 1_000_000L;
		for (int i = 0; i < 400; i++) assertFalse(trial.observe(now += 10_000_000L, 9_000_000L));
		for (int i = 0; i < 2500; i++) assertFalse(trial.observe(now += 500_000L, 20_000L));
		for (int i = 0; i < 40; i++) assertFalse(trial.observe(now += 10_000_000L, 9_000_000L));
	}

	@Test
	void automaticGlTrialIgnoresWarmupAndRequiresClusteredSlowSwaps() {
		var trial = new DxgiOwnershipPolicy.GlTrial();
		long now = 1_000_000L;
		for (int i = 0; i < 2_100; i++) {
			assertFalse(trial.observe(now += 1_000_000L, i < 4 ? 9_000_000L : 20_000L));
		}
		for (int burst = 0; burst < 2; burst++) {
			for (int i = 0; i < 2; i++) {
				assertFalse(trial.observe(now += 10_000_000L, 9_000_000L));
				for (int j = 0; j < 32; j++) assertFalse(trial.observe(now += 1_000_000L, 90_000L));
			}
			if (burst == 0) {
				for (int i = 0; i < 5100; i++) assertFalse(trial.observe(now += 1_000_000L, 90_000L));
			}
		}
		assertTrue(trial.observe(now += 10_000_000L, 9_000_000L));
		trial.reset();
		assertFalse(trial.observe(now += 10_000_000L, 9_000_000L));
	}

	@Test
	void latencyReductionWaitsForOutstandingWorkButIsBounded() {
		assertFalse(DxgiOwnershipPolicy.deferGlLatencyReduction(2, 6, 10, 2, 0));
		assertFalse(DxgiOwnershipPolicy.deferGlLatencyReduction(6, 2, 10, 8, 0));
		assertTrue(DxgiOwnershipPolicy.deferGlLatencyReduction(6, 2, 10, 6, 0));
		assertFalse(DxgiOwnershipPolicy.deferGlLatencyReduction(6, 2, 10, 6, 32));
		assertFalse(DxgiOwnershipPolicy.deferGlLatencyReduction(6, 2, 10, -1, 0));
	}

	@Test
	void onlyExplicitOptInAllowsDxgiAndExternalMemory() {
		assertFalse(DxgiOwnershipPolicy.isRequested(null));
		assertFalse(DxgiOwnershipPolicy.isRequested(""));
		assertFalse(DxgiOwnershipPolicy.isRequested("false"));
		assertFalse(DxgiOwnershipPolicy.isRequested("auto"));
		assertTrue(DxgiOwnershipPolicy.isRequested("true"));
		assertTrue(DxgiOwnershipPolicy.isRequested("FORCE"));
	}

	@Test
	void entersOnlyOnUncappedThroughputFrame() {
		assertTrue(DxgiOwnershipPolicy.shouldUseDxgi(false, false, true, false, false));
		assertFalse(DxgiOwnershipPolicy.shouldUseDxgi(false, false, false, false, true));
		assertFalse(DxgiOwnershipPolicy.shouldUseDxgi(false, false, false, false, false));
	}

	@Test
	void staysOnDxgiThroughTransientMenuDisconnectPauseAndUnfocusedStates() {
		assertTrue(DxgiOwnershipPolicy.shouldUseDxgi(true, false, false, false, true));
		assertTrue(DxgiOwnershipPolicy.needsPromptDisplayDrain(false, true));
		assertFalse(DxgiOwnershipPolicy.needsPromptDisplayDrain(true, false));
		assertFalse(DxgiOwnershipPolicy.needsPromptDisplayDrain(true, true));
	}

	@Test
	void releasesImmediatelyWhenNativeRequiredOrUserCapConfigured() {
		// Native blockers (VSync, minimized, exclusive fullscreen, capture, ULTRA, OOD)
		assertFalse(DxgiOwnershipPolicy.shouldUseDxgi(true, true, true, false, false));
		assertFalse(DxgiOwnershipPolicy.shouldUseDxgi(true, true, false, false, true));
		// Explicit user gameplay FPS cap releases even while paused/in menu
		assertFalse(DxgiOwnershipPolicy.shouldUseDxgi(true, false, true, true, false));
		assertFalse(DxgiOwnershipPolicy.shouldUseDxgi(true, false, false, true, true));
		// Non-transient non-uncapped frame does not stay on DXGI
		assertFalse(DxgiOwnershipPolicy.shouldUseDxgi(true, false, false, false, false));
	}

	@Test
	void relinquishedOwnershipDoesNotReenterDuringPauseOrMenuUntilUncappedGameplayReturns() {
		// Step 1: active uncapped gameplay enters DXGI
		assertTrue(DxgiOwnershipPolicy.shouldUseDxgi(false, false, true, false, false));
		// Step 2: user sets an FPS cap -> relinquishes DXGI immediately (ownsCurrentFrame becomes false)
		assertFalse(DxgiOwnershipPolicy.shouldUseDxgi(true, false, false, true, false));
		// Step 3: user opens PauseScreen while still capped -> must NOT re-enter DXGI
		assertFalse(DxgiOwnershipPolicy.shouldUseDxgi(false, false, false, true, true));
		// Step 4: user removes FPS cap while still paused -> still NOT uncapped gameplay, stays native
		assertFalse(DxgiOwnershipPolicy.shouldUseDxgi(false, false, false, false, true));
		// Step 5: user closes PauseScreen -> uncapped gameplay resumes -> re-enters DXGI cleanly
		assertTrue(DxgiOwnershipPolicy.shouldUseDxgi(false, false, true, false, false));
	}

	@Test
	void focusReturnOrUnpauseMidFrameRetainsStickyDxgiWhenFrameStartedTransient() {
		// Frame began unfocused (Stage 1 set uncappedThroughput=false, latched frameStartedTransient=true),
		// then Stage 1 poll delivered WM_SETFOCUS so live isTransient became false before acquireNextTexture.
		boolean liveTransient = false;
		boolean frameStartedTransient = true;
		assertTrue(DxgiOwnershipPolicy.shouldUseDxgi(true, false, false, false, liveTransient || frameStartedTransient),
			"Sticky DXGI must survive a mid-frame focus return or unpause without a 1-frame WSI handoff");

		// Even when a frame started transient, an explicit user FPS cap or native blocker still releases immediately.
		assertFalse(DxgiOwnershipPolicy.shouldUseDxgi(true, false, false, true, liveTransient || frameStartedTransient));
		assertFalse(DxgiOwnershipPolicy.shouldUseDxgi(true, true, false, false, liveTransient || frameStartedTransient));

		// Fresh entry (dxgiAlreadyActive == false) never uses frameStartedTransient to enter DXGI.
		assertFalse(DxgiOwnershipPolicy.shouldUseDxgi(false, false, false, false, liveTransient || frameStartedTransient));
	}
}
