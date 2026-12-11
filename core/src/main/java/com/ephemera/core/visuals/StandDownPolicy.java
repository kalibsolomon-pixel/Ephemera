package com.ephemera.core.visuals;

/**
 * Pure policy for deciding whether a built-in Ephemera visual lighting feature is standing down
 * for an external shader pack, a competing mod, or custom shader hooks.
 *
 * <p>Stand-down reasons are only reported when the feature's own config toggle is enabled, so
 * disabled opt-in features (such as Held World Light by default) never show spurious warnings.
 */
public final class StandDownPolicy {
	public enum Kind {
		SHADER_PACK,
		MOD,
		HOOKS
	}

	/** Structured stand-down reason; {@code modId} is non-null only when {@code kind == Kind.MOD}. */
	public record Reason(Kind kind, String modId) {}

	private StandDownPolicy() {}

	/**
	 * Stand-down reason for Entity Dynamic Lights, or {@code null} when not standing down
	 * (including when the feature is disabled in config).
	 */
	public static Reason dynamicLights(boolean configEnabled, boolean externalShaders,
									   String dynamicLightCompetitorId, boolean hooksOwnDynamicLighting) {
		if (!configEnabled) {
			return null;
		}
		if (externalShaders) {
			return new Reason(Kind.SHADER_PACK, null);
		}
		if (dynamicLightCompetitorId != null) {
			return new Reason(Kind.MOD, dynamicLightCompetitorId);
		}
		if (!hooksOwnDynamicLighting) {
			return new Reason(Kind.HOOKS, null);
		}
		return null;
	}

	/**
	 * Stand-down reason for Held World Light (terrain), or {@code null} when not standing down
	 * (including when the feature is disabled in config).
	 */
	public static Reason heldWorldLight(boolean configEnabled, boolean externalShaders,
										String dynamicLightCompetitorId, String terrainConflictId,
										boolean hooksOwnHeldWorldLight) {
		if (!configEnabled) {
			return null;
		}
		if (externalShaders) {
			return new Reason(Kind.SHADER_PACK, null);
		}
		if (dynamicLightCompetitorId != null) {
			return new Reason(Kind.MOD, dynamicLightCompetitorId);
		}
		if (terrainConflictId != null) {
			return new Reason(Kind.MOD, terrainConflictId);
		}
		if (!hooksOwnHeldWorldLight) {
			return new Reason(Kind.HOOKS, null);
		}
		return null;
	}

	/**
	 * Unconditional blocking reason for disabling a toggle in the Visuals UI (regardless of whether
	 * the toggle is currently on or off, so the user sees why flipping it won't take effect).
	 */
	public static Reason blockerForDynamicLights(boolean externalShaders, String dynamicLightCompetitorId) {
		if (externalShaders) {
			return new Reason(Kind.SHADER_PACK, null);
		}
		if (dynamicLightCompetitorId != null) {
			return new Reason(Kind.MOD, dynamicLightCompetitorId);
		}
		return null;
	}

	/** Unconditional blocking reason for disabling the Held World Light toggle in the Visuals UI. */
	public static Reason blockerForHeldWorldLight(boolean externalShaders, String dynamicLightCompetitorId,
												  String terrainConflictId) {
		if (externalShaders) {
			return new Reason(Kind.SHADER_PACK, null);
		}
		if (dynamicLightCompetitorId != null) {
			return new Reason(Kind.MOD, dynamicLightCompetitorId);
		}
		if (terrainConflictId != null) {
			return new Reason(Kind.MOD, terrainConflictId);
		}
		return null;
	}
}
