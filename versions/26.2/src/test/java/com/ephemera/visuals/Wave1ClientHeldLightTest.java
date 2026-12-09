package com.ephemera.visuals;

import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Verifies the held-light offset lands on the hand actually holding the light. */
class Wave1ClientHeldLightTest {
	@BeforeAll
	static void bootstrap() {
		// The classes under test hold Minecraft statics (BlockPos / Direction) in their initializers.
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
	}

	private static final double EPS = 1e-9;

	@Test
	void facingSouthRightHandIsWest() {
		// yaw 0: fwd = (-sin 0, cos 0) = (0, +1) -> South. Player-right is West (-X).
		assertEquals(-1.0, HeldWorldLightTracker.handSideX(0.0, 1.0, true), EPS);
		assertEquals(0.0, HeldWorldLightTracker.handSideZ(0.0, 1.0, true), EPS);
		assertEquals(1.0, HeldWorldLightTracker.handSideX(0.0, 1.0, false), EPS);
		assertEquals(0.0, HeldWorldLightTracker.handSideZ(0.0, 1.0, false), EPS);
	}

	@Test
	void facingEastRightHandIsSouth() {
		// yaw -90: fwd = (+1, 0) -> East. Player-right is South (+Z), left is North (-Z).
		assertEquals(0.0, HeldWorldLightTracker.handSideX(1.0, 0.0, true), EPS);
		assertEquals(1.0, HeldWorldLightTracker.handSideZ(1.0, 0.0, true), EPS);
		assertEquals(-1.0, HeldWorldLightTracker.handSideZ(1.0, 0.0, false), EPS);
	}

	@Test
	void sideVectorIsPerpendicularToForward() {
		for (int deg = 0; deg < 360; deg += 15) {
			double rad = Math.toRadians(deg);
			double fwdX = -Math.sin(rad);
			double fwdZ = Math.cos(rad);
			double sx = HeldWorldLightTracker.handSideX(fwdX, fwdZ, true);
			double sz = HeldWorldLightTracker.handSideZ(fwdX, fwdZ, true);
			assertEquals(0.0, fwdX * sx + fwdZ * sz, EPS, "dot at yaw " + deg);
			// Right hand stays on the same side of forward at every yaw (cross product Y = -1).
			assertEquals(-1.0, fwdZ * sx - fwdX * sz, EPS, "handedness at yaw " + deg);
		}
	}
}
