package com.ephemera.engine.common;

import net.minecraft.world.level.Level;
import net.minecraft.world.level.material.FluidState;

/** Version-specific guards for direct section reads and fluid flow. */
public final class LevelAccess {
	private LevelAccess() {}

	public static boolean isDebug(Level level) {
		return false;
	}

	public static boolean isFalling(FluidState state) {
		return state.isFalling();
	}
}
