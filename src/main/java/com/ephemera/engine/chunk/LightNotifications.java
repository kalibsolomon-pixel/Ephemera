package com.ephemera.engine.chunk;

import net.minecraft.world.level.LightLayer;

/**
 * The light engine reports a section both when its light changed and when it has merely been set up,
 * which reading a chunk does for all its sections and their neighbours. Only the first is a reason to
 * save the chunk.
 */
public final class LightNotifications {
	private LightNotifications() {}

	/** The server's chunk cache: takes one batch in one server task instead of a task per section. */
	public interface Target {
		void ephemera$onLightUpdates(LightLayer layer, long[] changed, long[] setUp);
	}

	/** On the server's chunk holder. */
	public interface Holder {
		boolean ephemera$sectionLightSetUp(LightLayer layer, int sectionY);
	}
}
