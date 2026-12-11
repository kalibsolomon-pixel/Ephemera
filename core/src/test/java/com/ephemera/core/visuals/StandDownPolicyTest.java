package com.ephemera.core.visuals;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class StandDownPolicyTest {
	@Test
	void disabledFeatureNeverReportsStandDown() {
		assertNull(StandDownPolicy.heldWorldLight(false, true, "lambdynlights", "sodium", false));
		assertNull(StandDownPolicy.dynamicLights(false, true, "lambdynlights", false));
	}

	@Test
	void shaderPackTakesPriorityOverCompetingModAndHooks() {
		var dyn = StandDownPolicy.dynamicLights(true, true, "lambdynlights", false);
		assertEquals(new StandDownPolicy.Reason(StandDownPolicy.Kind.SHADER_PACK, null), dyn);

		var held = StandDownPolicy.heldWorldLight(true, true, "lambdynlights", "sodium", false);
		assertEquals(new StandDownPolicy.Reason(StandDownPolicy.Kind.SHADER_PACK, null), held);
	}

	@Test
	void reportsModConflictOnlyForAffectedEnabledFeature() {
		// With LambDynamicLights installed: dynamic lights (enabled) reports MOD, held light (disabled) is null.
		assertEquals(
			new StandDownPolicy.Reason(StandDownPolicy.Kind.MOD, "lambdynlights"),
			StandDownPolicy.dynamicLights(true, false, "lambdynlights", true));
		assertNull(StandDownPolicy.heldWorldLight(false, false, "lambdynlights", null, true));

		// With Sodium installed: dynamic lights stays active (null), held light (when enabled) reports sodium.
		assertNull(StandDownPolicy.dynamicLights(true, false, null, true));
		assertEquals(
			new StandDownPolicy.Reason(StandDownPolicy.Kind.MOD, "sodium"),
			StandDownPolicy.heldWorldLight(true, false, null, "sodium", true));
	}

	@Test
	void reportsHooksWhenShaderIntegrationWithholdsOwnership() {
		assertEquals(
			new StandDownPolicy.Reason(StandDownPolicy.Kind.HOOKS, null),
			StandDownPolicy.dynamicLights(true, false, null, false));
		assertEquals(
			new StandDownPolicy.Reason(StandDownPolicy.Kind.HOOKS, null),
			StandDownPolicy.heldWorldLight(true, false, null, null, false));
	}

	@Test
	void uiBlockersReportConflictsRegardlessOfToggleState() {
		assertEquals(
			new StandDownPolicy.Reason(StandDownPolicy.Kind.MOD, "lambdynlights"),
			StandDownPolicy.blockerForDynamicLights(false, "lambdynlights"));
		assertEquals(
			new StandDownPolicy.Reason(StandDownPolicy.Kind.MOD, "sodium"),
			StandDownPolicy.blockerForHeldWorldLight(false, null, "sodium"));
		assertNull(StandDownPolicy.blockerForDynamicLights(false, null));
		assertNull(StandDownPolicy.blockerForHeldWorldLight(false, null, null));
	}
}
