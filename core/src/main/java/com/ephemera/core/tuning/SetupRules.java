package com.ephemera.core.tuning;

import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.tuning.PcProfile.Tier;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which values each setup accepts. A value that already fits is left alone, so a setup changes as little
 * as it can. Keys are {@link EphemeraConfig} fields and the translation keys of Minecraft's options.
 */
public final class SetupRules {
	/** {@link #REPAIR} only corrects what is a bad fit for the PC and has no opinion on looks. */
	public enum Goal { MAX_FPS, BALANCED, QUALITY, LOW_END, REPAIR }

	/** Returns {@code value} itself when it fits, else the nearest one that does. */
	public interface Rule {
		Object fix(Object value);
	}

	/** Faster with the same picture. Newly added ones are picked up by their name. */
	private static final List<String> OPTIMIZATIONS = List.of("terrain", "backend", "entity", "blockEntity", "blockState", "signText",
		"itemFrame", "painting", "weather", "cloudFace", "gui", "particle", "memory", "engine", "network", "framePacer",
		"loadingNonBlockingReload");
	/** A matter of taste in spite of the name: whether frames may tear. */
	private static final Set<String> TASTE = Set.of("backendVulkanMailboxUncapped");
	private static final List<String> VISUALS = List.of("visualSmoothFog", "visualGradientDithering", "visualEnhancedAmbientOcclusion",
		"visualSmoothChunkFade", "visualSmoothEntityLighting", "visualSmoothLightmap", "visualSmoothThirdPersonCamera",
		"visualSmoothEyeHeight", "visualSmoothFov", "visualDynamicLights", "visualCrispMipmaps", "visualAtmosphericHorizon");
	/** Below this share of the wanted frame rate a PC counts as too slow for its settings. */
	private static final double KEEPS_UP = 0.9;

	private SetupRules() {}

	/** What to change, by key, and how many steps lighter than the PC's parts suggest. Empty when everything fits. */
	public record Plan(int lighter, Map<String, Object> changes) {}

	/**
	 * The changes for {@code goal}. {@code lighter} is what an earlier plan for the same goal returned, or
	 * 0. A setup that is already in place and still {@code tooSlow} goes lighter.
	 */
	public static Plan plan(Goal goal, PcProfile pc, Map<String, Object> values, int lighter, boolean tooSlow) {
		// Even a PC with many CPU threads can have a weak GPU. Start Low-end PC at BASIC.
		int best = (goal == Goal.LOW_END ? Tier.BASIC : pc.tier()).ordinal();
		int steps = goal == Goal.REPAIR ? 0 : Math.clamp(lighter, 0, best);
		Map<String, Object> changes = changes(goal, pc, best - steps, values);
		if (tooSlow && goal != Goal.REPAIR) {
			for (int next = steps + 1; changes.isEmpty() && next <= best; next++) {
				changes = changes(goal, pc, best - next, values);
				if (!changes.isEmpty()) steps = next;
			}
		}
		return new Plan(steps, changes);
	}

	/** {@code fps} and {@code wanted} of 0 mean unknown. */
	public static boolean tooSlow(int fps, int wanted) {
		return fps > 0 && wanted > 0 && fps < wanted * KEEPS_UP;
	}

	private static Map<String, Object> changes(Goal goal, PcProfile pc, int tier, Map<String, Object> values) {
		Map<String, Rule> rules = rules(goal, Tier.values()[tier], pc);
		Map<String, Object> changes = new LinkedHashMap<>();
		values.forEach((key, value) -> {
			Rule rule = rules.get(key);
			if (rule == null || value == null) return;
			Object fixed = rule.fix(value);
			if (!value.equals(fixed)) changes.put(key, fixed);
		});
		return changes;
	}

	static Map<String, Rule> rules(Goal goal, Tier tier, PcProfile pc) {
		Map<String, Rule> r = new LinkedHashMap<>();
		if (goal == Goal.LOW_END) {
			lowEnd(r, tier == Tier.MINIMAL);
			return r;
		}
		boolean slow = tier.compareTo(Tier.BASIC) <= 0;
		for (String field : optimizations()) r.put(field, one(true));
		r.put("leavesCullingMode", one("DEPTH", "CHECK_SURROUNDING", "FAST_OPAQUE"));
		// More builders than processors only take time from the frame. 0 lets Ephemera choose.
		r.put("chunkBuilderThreads", value -> value instanceof Integer n && n > Math.max(1, pc.threads() - 1) ? (Object) 0 : value);
		r.put("maxSectionUploadsPerFrameMs", range(1, 8));
		switch (goal) {
			case REPAIR -> repair(r, slow);
			case MAX_FPS -> maxFps(r, tier, slow, pc.hz());
			case BALANCED -> balanced(r, tier, slow);
			case QUALITY -> quality(r, tier, slow);
		}
		// Far chunks fill the memory first.
		if (pc.heapMb() < 3000) {
			Rule distance = r.get("options.renderDistance");
			r.put("options.renderDistance", value -> range(2, 16).fix(distance == null ? value : distance.fix(value)));
		}
		return r;
	}

	private static void repair(Map<String, Rule> r, boolean slow) {
		if (!slow) return;
		r.put("options.renderDistance", range(2, 12));
		r.put("options.simulationDistance", range(2, 10));
		r.put("options.entityDistanceScaling", range(0, 1));
		r.put("options.improvedTransparency", one(false));
		r.put("options.textureFiltering", one("NONE", "ANISOTROPIC"));
		r.put("visualAnisotropicLevel", range(0, 4));
		r.put("engineParallelChunkLoading", one(false));
		r.put("visualHeldWorldLight", one(false));
	}

	private static void lighterEffects(Map<String, Rule> r, boolean slow) {
		r.put("options.biomeBlendRadius", range(0, slow ? 0 : 1));
		r.put("options.weatherRadius", range(0, slow ? 3 : 5));
		r.put("options.renderClouds", one("OFF"));
		r.put("options.particles", slow ? one("MINIMAL") : one("DECREASED", "MINIMAL"));
		r.put("options.entityShadows", one(false));
		r.put("options.cutoutLeaves", one(false));
		r.put("options.improvedTransparency", one(false));
		r.put("options.textureFiltering", one("NONE"));
		r.put("options.chunkFade", range(0, 0));
		r.put("options.accessibility.menu_background_blurriness", range(0, 0));
		if (slow) r.put("options.ao", one(false));
		r.put("visualAnisotropicLevel", range(0, slow ? 0 : 2));
		r.put("visualDynamicLights", one(false));
		r.put("visualHeldWorldLight", one(false));
		r.put("visualSmoothChunkFade", one(false));
	}

	/** Reduce work in busy scenes without changing the player's frame pacing or driver overrides. */
	private static void lowEnd(Map<String, Rule> r, boolean minimal) {
		lighterEffects(r, true);
		r.put("options.renderDistance", range(2, minimal ? 5 : 8));
		r.put("options.simulationDistance", range(2, 5));
		r.put("drawDistanceLimits", one(true));
		r.put("drawDistanceDetails", range(8, minimal ? 12 : 20));
		r.put("drawDistanceBlockEntities", range(8, minimal ? 16 : 24));
		r.put("drawDistanceSignText", range(8, minimal ? 12 : 16));
		r.put("drawDistanceParticles", range(8, minimal ? 12 : 20));
		r.put("particleCulling", one(true));
		r.put("maxParticlesPerSheet", range(512, minimal ? 512 : 1024));
	}

	private static void maxFps(Map<String, Rule> r, Tier tier, boolean slow, int hz) {
		lighterEffects(r, slow);
		r.put("options.renderDistance", range(2, pick(tier, 5, 8, 10, 12)));
		r.put("options.simulationDistance", range(2, pick(tier, 5, 5, 8, 8)));
		r.put("options.entityDistanceScaling", range(0, tier == Tier.MINIMAL ? 0.5 : slow ? 0.75 : 1));
		r.put("options.prioritizeChunkUpdates", one("NONE"));
		r.put("options.vsync", one(false));
		// Frames the screen cannot show only heat up a weak PC, which then slows down.
		int limit = slow && hz > 0 ? Math.clamp((hz + 9) / 10 * 10, 60, 250) : 0;
		// Minecraft's slider ends in "Unlimited" at 260. Ephemera's own limit uses 0 for it.
		r.put("options.framerateLimit", limit == 0 ? range(260, 260) : range(limit, limit));
		r.put("extendedFpsLimit", range(limit, limit));
		r.put("backendVulkanLowLatency", one("REFLEX", "OFF"));
		r.put("engineParallelChunkLoading", one(false));
		r.put("drawDistanceLimits", one(true));
		r.put("maxParticlesPerSheet", range(512, 4096));
		r.put("guiGlintFps", range(10, 20));
	}

	private static void balanced(Map<String, Rule> r, Tier tier, boolean slow) {
		r.put("options.renderDistance", range(pick(tier, 5, 8, 10, 12), pick(tier, 6, 10, 14, 20)));
		r.put("options.simulationDistance", range(5, pick(tier, 5, 6, 10, 12)));
		r.put("options.entityDistanceScaling", range(slow ? 0.5 : 0.75, tier == Tier.MINIMAL ? 0.75 : 1));
		r.put("options.biomeBlendRadius", range(0, slow ? 1 : 3));
		r.put("options.weatherRadius", range(3, slow ? 5 : 10));
		r.put("options.improvedTransparency", one(false));
		r.put("options.textureFiltering", slow ? one("NONE") : one("NONE", "ANISOTROPIC"));
		r.put("maxParticlesPerSheet", range(2048, 16384));
		r.put("visualAnisotropicLevel", range(0, slow ? 2 : 8));
		r.put("engineParallelChunkLoading", one(false));
		if (slow) {
			r.put("options.renderClouds", one("FAST", "OFF"));
			r.put("options.particles", one("DECREASED", "MINIMAL"));
			r.put("options.entityShadows", one(false));
			r.put("visualHeldWorldLight", one(false));
		}
		if (tier == Tier.MINIMAL) {
			r.put("options.renderClouds", one("OFF"));
			r.put("options.cutoutLeaves", one(false));
			r.put("visualDynamicLights", one(false));
		}
	}

	private static void quality(Map<String, Rule> r, Tier tier, boolean slow) {
		r.put("options.renderDistance", range(pick(tier, 6, 10, 14, 20), pick(tier, 8, 12, 20, 64)));
		r.put("options.simulationDistance", range(5, pick(tier, 6, 8, 12, 64)));
		r.put("options.entityDistanceScaling", range(1, tier == Tier.STRONG ? 5 : slow ? 1 : 1.5));
		r.put("options.biomeBlendRadius", range(slow ? 1 : 2, slow ? 2 : 7));
		r.put("options.weatherRadius", range(slow ? 5 : 10, 10));
		r.put("options.renderClouds", slow ? one("FAST", "FANCY") : one("FANCY"));
		r.put("options.particles", one("ALL"));
		r.put("options.entityShadows", one(true));
		r.put("options.cutoutLeaves", one(true));
		r.put("options.ao", one(true));
		r.put("options.vignette", one(true));
		r.put("options.mipmapLevels", range(4, 4));
		r.put("options.chunkFade", range(0.5, 2));
		r.put("options.textureFiltering", slow ? one("NONE", "ANISOTROPIC") : one("ANISOTROPIC", "RGSS"));
		if (tier != Tier.STRONG) r.put("options.improvedTransparency", one(false));
		r.put("drawDistanceLimits", one(false));
		r.put("maxParticlesPerSheet", range(slow ? 8192 : 16384, 65536));
		r.put("guiGlintFps", range(60, 240));
		r.put("visualAnisotropicLevel", range(slow ? 2 : 8, slow ? 4 : 16));
		for (String visual : VISUALS) r.put(visual, one(true));
	}

	/** On by default, and named like something that saves time. */
	static List<String> optimizations() {
		EphemeraConfig defaults = new EphemeraConfig();
		List<String> names = new ArrayList<>();
		for (Field field : EphemeraConfig.class.getFields()) {
			String name = field.getName();
			if (field.getType() != boolean.class || TASTE.contains(name) || OPTIMIZATIONS.stream().noneMatch(name::startsWith)) continue;
			try {
				if (field.getBoolean(defaults)) names.add(name);
			} catch (IllegalAccessException e) {
				throw new IllegalStateException(e);
			}
		}
		return names;
	}

	private static int pick(Tier tier, int minimal, int basic, int standard, int strong) {
		return switch (tier) {
			case MINIMAL -> minimal;
			case BASIC -> basic;
			case STANDARD -> standard;
			case STRONG -> strong;
		};
	}

	/** Numbers from {@code min} to {@code max}, in the type the setting has. */
	private static Rule range(double min, double max) {
		return value -> {
			if (!(value instanceof Number number)) return value;
			double now = number.doubleValue();
			if (now >= min && now <= max) return value;
			double fixed = now < min ? min : max;
			if (value instanceof Integer) return (int) fixed;
			if (value instanceof Float) return (float) fixed;
			return value instanceof Double ? (Object) fixed : value;
		};
	}

	private static Rule one(boolean wanted) {
		return value -> value instanceof Boolean ? (Object) wanted : value;
	}

	/** Any of the named choices, the first one if it has to change. One the game does not know is left out. */
	private static Rule one(String... names) {
		return value -> {
			if (!(value instanceof Enum<?> now) || List.of(names).contains(now.name())) return value;
			for (Object choice : now.getDeclaringClass().getEnumConstants()) {
				if (((Enum<?>) choice).name().equals(names[0])) return choice;
			}
			return value;
		};
	}
}
