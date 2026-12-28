package com.ephemera.core.tuning;

import static org.junit.jupiter.api.Assertions.*;

import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.tuning.PcProfile.Tier;
import com.ephemera.core.tuning.SetupRules.Goal;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SetupRulesTest {
	private enum Clouds { OFF, FAST, FANCY }
	private enum Filter { NONE, RGSS, ANISOTROPIC }
	private enum Particles { ALL, DECREASED, MINIMAL }

	private static final PcProfile LAPTOP = PcProfile.of("Intel(R) HD Graphics 4000", "Intel", 4, 2048, 60);
	private static final PcProfile DESKTOP = PcProfile.of("NVIDIA GeForce RTX 3060/PCIe/SSE2", "NVIDIA Corporation", 16, 6144, 60);

	private static Map<String, Object> settings() {
		Map<String, Object> v = new LinkedHashMap<>();
		v.put("options.renderDistance", 16);
		v.put("options.simulationDistance", 12);
		v.put("options.entityDistanceScaling", 1.0);
		v.put("options.renderClouds", Clouds.FANCY);
		v.put("options.particles", Particles.ALL);
		v.put("options.textureFiltering", Filter.RGSS);
		v.put("options.vsync", true);
		v.put("options.framerateLimit", 120);
		v.put("options.fov", 90);
		v.put("engineFastLighting", false);
		v.put("chunkBuilderThreads", 6);
		return v;
	}

	private static Map<String, Object> apply(Goal goal, PcProfile pc, Map<String, Object> values, boolean tooSlow) {
		Map<String, Object> next = new LinkedHashMap<>(values);
		next.putAll(SetupRules.plan(goal, pc, values, 0, tooSlow).changes());
		return next;
	}

	@Test
	void pcsAreSortedByTheirParts() {
		assertEquals(Tier.BASIC, LAPTOP.tier());
		assertEquals(Tier.STRONG, DESKTOP.tier());
		assertEquals(Tier.BASIC, PcProfile.of("AMD Radeon(TM) Vega 8 Graphics", "ATI Technologies Inc.", 8, 4096, 60).tier());
		assertEquals(Tier.STANDARD, PcProfile.of("AMD Radeon 780M Graphics", "ATI Technologies Inc.", 16, 4096, 60).tier());
		assertEquals(Tier.STANDARD, PcProfile.of("AMD Radeon RX 580", "ATI Technologies Inc.", 8, 4096, 60).tier());
		assertEquals(Tier.BASIC, PcProfile.of("llvmpipe (LLVM 17)", "Mesa", 8, 4096, 60).tier());
		assertEquals(Tier.STRONG, PcProfile.of(null, null, 16, 4096, 60).tier());
	}

	@Test
	void maxFpsLowersWhatCostsAndLeavesTheRest() {
		Map<String, Object> v = apply(Goal.MAX_FPS, LAPTOP, settings(), false);
		assertEquals(8, v.get("options.renderDistance"));
		assertEquals(0.75, v.get("options.entityDistanceScaling"));
		assertEquals(Clouds.OFF, v.get("options.renderClouds"));
		assertEquals(Particles.MINIMAL, v.get("options.particles"));
		assertEquals(Filter.NONE, v.get("options.textureFiltering"));
		assertEquals(false, v.get("options.vsync"));
		assertEquals(60, v.get("options.framerateLimit"), "more than the screen shows only makes heat");
		assertEquals(260, apply(Goal.MAX_FPS, DESKTOP, settings(), false).get("options.framerateLimit"));
		assertEquals(90, v.get("options.fov"));
		assertEquals(true, v.get("engineFastLighting"));
		assertEquals(0, v.get("chunkBuilderThreads"));
		Map<String, Object> low = settings();
		low.put("options.renderDistance", 4);
		assertEquals(4, apply(Goal.MAX_FPS, LAPTOP, low, false).get("options.renderDistance"), "never raised");
	}

	@Test
	void lowEndOnlyLowersRenderingCostsEvenOnAManyCorePc() {
		var values = settings();
		values.putAll(Map.of("drawDistanceLimits", false, "drawDistancePlayers", 100,
			"drawDistanceDetails", 24, "drawDistanceBlockEntities", 32, "drawDistanceSignText", 8,
			"drawDistanceParticles", 24, "maxParticlesPerSheet", 16384, "particleCulling", false));
		values.putAll(Map.of("options.weatherRadius", 10, "options.biomeBlendRadius", 4,
			"options.entityShadows", true, "backendVulkanMailboxUncapped", false, "extendedFpsLimit", 90,
			"terrainMultiDraw", false, "visualDynamicLights", true, "engineParallelChunkLoading", true));
		for (PcProfile pc : new PcProfile[] {LAPTOP, DESKTOP}) {
			var v = apply(Goal.LOW_END, pc, values, false);
			assertEquals(8, v.get("options.renderDistance"));
			assertEquals(5, v.get("options.simulationDistance"));
			assertEquals(3, v.get("options.weatherRadius"));
			assertEquals(0, v.get("options.biomeBlendRadius"));
			assertEquals(Particles.MINIMAL, v.get("options.particles"));
			assertEquals(Clouds.OFF, v.get("options.renderClouds"));
			assertEquals(false, v.get("options.entityShadows"));
			assertEquals(false, v.get("visualDynamicLights"));
			assertEquals(true, v.get("drawDistanceLimits"));
			assertEquals(20, v.get("drawDistanceDetails"));
			assertEquals(24, v.get("drawDistanceBlockEntities"));
			assertEquals(20, v.get("drawDistanceParticles"));
			assertEquals(true, v.get("particleCulling"));
			assertEquals(1024, v.get("maxParticlesPerSheet"));
			var lighter = SetupRules.plan(Goal.LOW_END, pc, v, 0, true);
			assertEquals(1, lighter.lighter());
			v.putAll(lighter.changes());
			assertEquals(5, v.get("options.renderDistance"));
			assertEquals(512, v.get("maxParticlesPerSheet"));
			assertEquals(12, v.get("drawDistanceParticles"));
			assertTrue(SetupRules.plan(Goal.LOW_END, pc, v, 1, true).changes().isEmpty());
			for (String key : new String[] {"drawDistanceSignText", "drawDistancePlayers", "options.entityDistanceScaling",
					"options.vsync", "options.framerateLimit", "extendedFpsLimit", "backendVulkanMailboxUncapped",
					"terrainMultiDraw", "engineParallelChunkLoading", "chunkBuilderThreads"}) {
				assertEquals(values.get(key), v.get(key), key);
			}
		}
	}

	@Test
	void repairTouchesNoTasteOnAFastPc() {
		assertEquals(Map.of("engineFastLighting", true), SetupRules.plan(Goal.REPAIR, DESKTOP, settings(), 0, true).changes());
		var laptop = SetupRules.plan(Goal.REPAIR, LAPTOP, settings(), 0, true).changes();
		assertEquals(12, laptop.get("options.renderDistance"));
		assertEquals(Filter.NONE, laptop.get("options.textureFiltering"));
		assertFalse(laptop.containsKey("options.renderClouds"));
		assertFalse(laptop.containsKey("options.vsync"));
	}

	@Test
	void everySetupIsStableAndStepsDownOnlyWhileTooSlow() {
		for (PcProfile pc : new PcProfile[] {LAPTOP, DESKTOP}) {
			for (Goal goal : Goal.values()) {
				Map<String, Object> v = apply(goal, pc, settings(), true);
				int lighter = 0, distance = (int) v.get("options.renderDistance");
				assertTrue(SetupRules.plan(goal, pc, v, 0, false).changes().isEmpty(), goal + " is in place");
				for (int step = 0; step <= Tier.values().length; step++) {
					var plan = SetupRules.plan(goal, pc, v, lighter, true);
					if (plan.changes().isEmpty()) break;
					assertTrue(plan.lighter() > lighter && step < Tier.values().length, goal + " ends");
					lighter = plan.lighter();
					v.putAll(plan.changes());
					assertTrue((int) v.get("options.renderDistance") <= distance);
					distance = (int) v.get("options.renderDistance");
					assertTrue(SetupRules.plan(goal, pc, v, lighter, false).changes().isEmpty(), "a lighter step stays in place");
				}
				assertEquals(goal != Goal.REPAIR, lighter > 0, goal.name());
			}
		}
	}

	@Test
	void lowSettingsOnAFastPcAreRaised() {
		Map<String, Object> low = settings();
		low.put("options.renderDistance", 6);
		assertEquals(12, apply(Goal.BALANCED, DESKTOP, low, false).get("options.renderDistance"));
		assertEquals(20, apply(Goal.QUALITY, DESKTOP, low, false).get("options.renderDistance"));
	}

	@Test
	void goalsDoNotOverlapAtTheDefaults() {
		Map<String, Object> fast = apply(Goal.MAX_FPS, DESKTOP, settings(), false);
		Map<String, Object> pretty = apply(Goal.QUALITY, DESKTOP, settings(), false);
		assertFalse(SetupRules.plan(Goal.QUALITY, DESKTOP, fast, 0, false).changes().isEmpty());
		assertFalse(SetupRules.plan(Goal.MAX_FPS, DESKTOP, pretty, 0, false).changes().isEmpty());
		assertEquals(20, pretty.get("options.renderDistance"));
		PcProfile tight = PcProfile.of("NVIDIA GeForce GTX 1650", "NVIDIA Corporation", 8, 2048, 60);
		Map<String, Object> far = settings();
		far.put("options.renderDistance", 32);
		assertEquals(16, apply(Goal.QUALITY, tight, far, false).get("options.renderDistance"), "little memory");
		assertEquals(16, apply(Goal.REPAIR, tight, far, false).get("options.renderDistance"), "little memory");
	}

	@Test
	void rulesNameRealSettingsAndKeepTheirTypes() throws Exception {
		for (Goal goal : Goal.values()) {
			for (Tier tier : Tier.values()) {
				EphemeraConfig config = new EphemeraConfig();
				for (var rule : SetupRules.rules(goal, tier, LAPTOP).entrySet()) {
					if (rule.getKey().startsWith("options.")) continue;
					var field = EphemeraConfig.class.getField(rule.getKey());
					field.set(config, rule.getValue().fix(field.get(config)));
				}
			}
		}
		var optimizations = SetupRules.optimizations();
		assertTrue(optimizations.contains("terrainMultiDraw") && optimizations.contains("engineFastLighting"));
		assertFalse(optimizations.contains("engineParallelChunkLoading"), "off by default");
		assertTrue(optimizations.stream().noneMatch(name -> name.startsWith("visual") || name.startsWith("diagnostics")
			|| name.startsWith("windows") || name.equals("modStandDownEnabled")));
	}

	@Test
	void unknownFrameRatesNeverCountAsSlow() {
		assertTrue(SetupRules.tooSlow(34, 60));
		assertFalse(SetupRules.tooSlow(58, 60));
		assertFalse(SetupRules.tooSlow(0, 60));
		assertFalse(SetupRules.tooSlow(34, 0));
	}
}
