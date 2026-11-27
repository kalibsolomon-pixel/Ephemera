package com.ephemera.render.terrain;

/**
 * Single-frame column-level neighbor-readiness cache on {@code SectionUpdateTracker}, active only
 * during {@code LevelExtractor.extract}'s visible-section scan so vertical sections in the same
 * chunk column share one 8-neighbor chunk + light readiness probe instead of repeating it up to
 * 24 times per frame.
 */
public interface SectionUpdateTrackerFrameCache {
	void ephemera$beginExtractFrame();

	void ephemera$endExtractFrame();

	/**
	 * Tight register-hoisted scan of {@code visibleElements[0..size)} against this tracker's
	 * rotating storage. Returns {@code false} only when every visible section is proven clean
	 * ({@code state == null || !state.isDirty()}), allowing {@code LevelExtractor.extract} to skip
	 * iterator allocation and per-section mixin dispatch on camera-rotation frames with zero dirty
	 * visible sections. Fails open (returns {@code true}) if fast storage access is unavailable.
	 */
	boolean ephemera$hasAnyDirtyVisible(Object[] visibleElements, int size);
}
