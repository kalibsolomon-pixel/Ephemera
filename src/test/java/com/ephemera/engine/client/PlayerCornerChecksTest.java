package com.ephemera.engine.client;

import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PlayerCornerChecksTest {
	private final PlayerCornerChecks checks = new PlayerCornerChecks();
	private final AABB body = new AABB(-0.3, 64, -0.3, 0.3, 65.8, 0.3);
	private final BlockPos left = new BlockPos(-1, 64, 0);
	private final BlockPos right = new BlockPos(0, 64, 0);

	@Test
	void clearColumnsAreSharedOnlyWithinOneBatch() {
		checks.begin(body);
		assertFalse(checks.knownClear(body, left));
		checks.record(left, false);
		assertFalse(checks.knownClear(body, right));
		checks.record(right, false);
		assertTrue(checks.knownClear(body, new BlockPos(0, 64, 0)));
		assertTrue(checks.knownClear(body, new BlockPos(-1, 64, 0)));
		assertFalse(checks.knownClear(body, left.north()));
		checks.end();
		assertFalse(checks.knownClear(body, right));
		checks.begin(body);
		assertFalse(checks.knownClear(body, left));
	}

	@Test
	void hittingAnObstacleOrChangingPoseEndsReuse() {
		checks.begin(body);
		checks.record(left, false);
		checks.record(right, true);
		assertFalse(checks.knownClear(body, right));
		assertFalse(checks.knownClear(body, left));
		checks.record(left, false);
		assertFalse(checks.knownClear(body, left));
		checks.begin(body);
		checks.record(right, false);
		assertFalse(checks.knownClear(body.move(0, 0.2, 0), right));
		assertFalse(checks.knownClear(body, right));
	}

	@Test
	void movingAScratchPositionCannotTransferClearance() {
		var cursor = new BlockPos.MutableBlockPos().set(left);
		checks.begin(body);
		checks.record(cursor, false);
		cursor.set(right);
		assertFalse(checks.knownClear(body, cursor));
		assertTrue(checks.knownClear(body, left));
	}
}
