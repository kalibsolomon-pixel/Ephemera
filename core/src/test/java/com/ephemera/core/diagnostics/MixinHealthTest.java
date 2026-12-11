package com.ephemera.core.diagnostics;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class MixinHealthTest {
	@Test
	void eligibleConfirmedAppliedAndFailedLifecycle() {
		String okMixin = "Wave12TestAppliedMixin";
		String failMixin = "Wave12TestFailedMixin";

		MixinHealth.recordEligible(okMixin);
		assertTrue(MixinHealth.isApplied(okMixin));
		assertFalse(MixinHealth.isConfirmedApplied(okMixin));

		MixinHealth.recordApplied(okMixin);
		assertTrue(MixinHealth.isConfirmedApplied(okMixin));
		assertTrue(MixinHealth.confirmedApplied().contains(okMixin));

		MixinHealth.recordEligible(failMixin);
		MixinHealth.recordApplied(failMixin);
		assertTrue(MixinHealth.isApplied(failMixin));

		MixinHealth.recordFailed(failMixin, "InjectionError");
		assertTrue(MixinHealth.hasFailed(failMixin));
		assertTrue(MixinHealth.hasAnyFailure());
		assertFalse(MixinHealth.isApplied(failMixin), "Failed mixin must no longer report as applied");
		assertFalse(MixinHealth.isConfirmedApplied(failMixin));
		assertTrue(MixinHealth.summary().contains("eligible"));
		assertTrue(MixinHealth.summary().contains("applied"));
		assertTrue(MixinHealth.summary().contains("failed"));
	}
}
