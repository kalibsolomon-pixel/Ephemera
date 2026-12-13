package com.ephemera.render.terrain;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;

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
	 * Single-pass register-hoisted scan of {@code visibleElements[0..size)} against this tracker's
	 * rotating storage, clearing {@code out} and appending every visible section whose
	 * {@code SectionDirtyState} is non-null and dirty in exact {@code visibleElements} order.
	 * Returns {@code true} when fast collection succeeded (with {@code out.isEmpty()} proving every
	 * visible section is clean), or clears {@code out} and returns {@code false} if fast storage
	 * access is unavailable (caller must fall back to vanilla's full iterator).
	 */
	boolean ephemera$collectDirtyVisible(
		ViewArea viewArea,
		Object[] visibleElements,
		int size,
		ObjectArrayList<SectionRenderDispatcher.RenderSection> out
	);
}
