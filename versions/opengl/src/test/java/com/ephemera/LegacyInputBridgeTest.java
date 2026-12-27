package com.ephemera;

import static org.junit.jupiter.api.Assertions.*;

import com.ephemera.render.pacing.EphemeraPacerRuntime;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Verifies the legacy OpenGL client publishes the input-sampling handshake without altering pacing limits. */
class LegacyInputBridgeTest {

	@AfterEach
	void tearDown() {
		EphemeraPacerRuntime.onSurfaceConfigured();
	}

	@Test
	void legacyInputBridgePublishesOwnershipAndConsumedCallbackOnly() {
		Map<String, Object> bridge = EphemeraClient.buildInputSamplingBridge();
		assertEquals(2, bridge.size());
		assertInstanceOf(BooleanSupplier.class, bridge.get("ownsInputSampling"));
		assertInstanceOf(Runnable.class, bridge.get("onExternalInputConsumed"));
		assertNull(bridge.get("setAuroraLimits"), "legacy bridge must not alter Aurora pacing limits");
		assertNull(bridge.get("ownsAuroraPacing"), "legacy bridge must not claim Aurora pacing ownership");

		// Verify the published callback wires through to EphemeraPacerRuntime cleanly.
		assertDoesNotThrow(() -> ((Runnable) bridge.get("onExternalInputConsumed")).run());
	}
}
