package com.ephemera.render.terrain;

import com.ephemera.core.terrain.RotatingGridMath;
import net.minecraft.client.RotatingSectionStorage;
import org.jspecify.annotations.Nullable;

/**
 * Direct render-thread read access to {@code RotatingSectionStorage}'s flat value array and
 * immutable window snapshot for hoisted clean-section pre-scans in {@code SectionUpdateTracker}.
 */
public interface RotatingSectionStorageFastAccess {
	RotatingSectionStorage.Value @Nullable [] ephemera$values();

	RotatingGridMath.@Nullable WindowState ephemera$window();

	int ephemera$minY();

	int ephemera$gridY();

	int ephemera$gridXZ();
}
