package com.ephemera.render.terrain;

/**
 * Callback implemented by {@code SectionUpdateTracker} to keep its L1-resident dirty bitset and
 * dirty counter synchronized with {@code SectionDirtyState} mutations.
 */
public interface SectionDirtyBitSink {
	void ephemera$setSlotDirty(int slot, boolean dirty);
}
