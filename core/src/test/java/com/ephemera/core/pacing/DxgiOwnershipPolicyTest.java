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
}
