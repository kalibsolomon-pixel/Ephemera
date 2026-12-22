package com.ephemera.render.culling;

public interface EntityVisibilityCache {
	boolean ephemera$excluded(long epoch);
	EntitySweepMemo ephemera$sweepMemo();
}
