package com.ephemera.core.diagnostics;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks eligible, confirmed-applied, stood-down (yielded to another mod), and failed mixins
 * with a zero-overhead fast path when all mixins are healthy.
 */
public final class MixinHealth {
	private static final Set<String> ELIGIBLE = ConcurrentHashMap.newKeySet();
	private static final Set<String> APPLIED = ConcurrentHashMap.newKeySet();
	private static final Map<String, String> STOOD_DOWN = new ConcurrentHashMap<>();
	private static final Map<String, String> FAILED = new ConcurrentHashMap<>();
	private static volatile boolean anyFailed = false;

	private MixinHealth() {}

	/** Records that a mixin passed stand-down and config checks in {@code shouldApplyMixin}. */
	public static void recordEligible(String mixinSimpleName) {
		if (!FAILED.containsKey(mixinSimpleName)) {
			ELIGIBLE.add(mixinSimpleName);
		}
	}

	/** Records that a mixin actually transformed its target class cleanly ({@code postApply}). */
	public static void recordApplied(String mixinSimpleName) {
		if (!FAILED.containsKey(mixinSimpleName)) {
			ELIGIBLE.add(mixinSimpleName);
			APPLIED.add(mixinSimpleName);
		}
	}

	public static void recordStoodDown(String mixinSimpleName, String ownerModId) {
		ELIGIBLE.remove(mixinSimpleName);
		APPLIED.remove(mixinSimpleName);
		STOOD_DOWN.put(mixinSimpleName, ownerModId);
	}

	public static void recordFailed(String mixinSimpleName, String reason) {
		ELIGIBLE.remove(mixinSimpleName);
		APPLIED.remove(mixinSimpleName);
		FAILED.put(mixinSimpleName, reason != null ? reason : "unknown");
		anyFailed = true;
	}

	public static boolean hasFailed(String mixinSimpleName) {
		return anyFailed && FAILED.containsKey(mixinSimpleName);
	}

	/**
	 * Zero-allocation active check for hot paths: true when the mixin is confirmed applied OR
	 * passed {@code shouldApplyMixin} (target class not loaded yet) and has not failed.
	 */
	public static boolean isApplied(String mixinSimpleName) {
		if (anyFailed && FAILED.containsKey(mixinSimpleName)) {
			return false;
		}
		return APPLIED.contains(mixinSimpleName) || ELIGIBLE.contains(mixinSimpleName);
	}

	/** True only after {@code postApply} has confirmed the mixin transformed its target class without failing. */
	public static boolean isConfirmedApplied(String mixinSimpleName) {
		return (!anyFailed || !FAILED.containsKey(mixinSimpleName)) && APPLIED.contains(mixinSimpleName);
	}

	public static boolean hasAnyFailure() {
		return anyFailed;
	}

	/** All active mixins (eligible or confirmed applied, excluding any that later failed). */
	public static Set<String> applied() {
		return Collections.unmodifiableSet(ELIGIBLE);
	}

	/** Mixins whose target classes have already completed {@code postApply} cleanly. */
	public static Set<String> confirmedApplied() {
		return Collections.unmodifiableSet(APPLIED);
	}

	public static Map<String, String> stoodDown() {
		return Collections.unmodifiableMap(STOOD_DOWN);
	}

	public static Map<String, String> failed() {
		return Collections.unmodifiableMap(FAILED);
	}

	public static String summary() {
		return "Ephemera mixins: " + ELIGIBLE.size() + " eligible (" + APPLIED.size() + " applied), "
			+ STOOD_DOWN.size() + " stood down, " + FAILED.size() + " failed";
	}
}
