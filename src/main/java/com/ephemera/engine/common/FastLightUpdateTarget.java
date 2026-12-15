package com.ephemera.engine.common;

import net.minecraft.world.level.LightLayer;

/**
 * Implemented by {@code ClientChunkCache} so {@code LayerLightSectionStorage#swapSectionMap} can
 * forward dirty section coordinates directly as a packed {@code long} without boxing a transient
 * {@code SectionPos} per updated section (~3.4 MB/6 s saved during chunk light updates).
 */
public interface FastLightUpdateTarget {
	void ephemera$onLightUpdate(LightLayer layer, long sectionNode);
}
