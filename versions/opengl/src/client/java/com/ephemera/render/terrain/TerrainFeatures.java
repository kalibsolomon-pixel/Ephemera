package com.ephemera.render.terrain;

import com.ephemera.EphemeraCommon;

public final class TerrainFeatures {
	private TerrainFeatures() {}

	public static boolean fastTranslucentSort() {
		var config = EphemeraCommon.config();
		return config.terrainEngineEnabled && config.terrainFastTranslucentSort;
	}
}
