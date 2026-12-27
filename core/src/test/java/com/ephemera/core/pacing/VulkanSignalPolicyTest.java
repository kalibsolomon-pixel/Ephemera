package com.ephemera.core.pacing;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VulkanSignalPolicyTest {
	@Test
	void replaySignalClusterAndRetainEvenFenceAndIdleTail() {
		var policy = new VulkanSignalPolicy();
		assertFalse(policy.record(0, 13_780_000));
		assertFalse(policy.record(17_000_000_000L, 10_160_000));
		assertFalse(policy.record(99_000_000_000L, 8_120_000));
		assertFalse(policy.record(100_000_000_000L, 100_000));
		assertFalse(policy.pair(691641, 691642, 101_000_000_000L));
		assertTrue(policy.record(103_000_000_000L, 8_810_000));
		assertFalse(policy.pair(691643, 691643, 103_500_000_000L));
		assertTrue(policy.pair(691643, 691644, 103_500_000_000L));
		assertFalse(policy.pair(691644, 691645, 103_500_000_000L));
		assertFalse(policy.record(104_000_000_000L, 9_000_000));
		assertFalse(policy.pair(691645, 691646, 105_000_000_000L));
	}

	@Test
	void aSkippedFenceIsCoveredByTheNextCopyEvenAcrossRecoveryExpiry() {
		var policy = new VulkanSignalPolicy();
		policy.record(1, 8_000_000);
		policy.record(2, 8_000_000);
		long completed = 0;
		for (long seq = 1; seq < 10000; seq++) {
			if (!policy.pair(seq, seq + 1, seq * 1_000_000L)) completed = seq;
			assertTrue(completed >= seq - 1);
			if ((seq & 1) == 0) assertEquals(seq, completed);
		}
	}
}
