package com.ephemera.core.pacing;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

final class DxgiOwnershipPolicyTest {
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
}
