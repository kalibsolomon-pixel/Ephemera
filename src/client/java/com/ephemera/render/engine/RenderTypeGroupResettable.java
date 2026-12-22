package com.ephemera.render.engine;

import net.minecraft.client.renderer.StagedVertexBuffer;

/**
 * Internal recycling hook implemented by {@code RenderTypeFeatureRenderer$Group} so
 * {@code RenderTypeFeatureRenderer} can pool group instances (and their pre-sized draw lists)
 * across frames without retaining per-frame draw or buffer references.
 */
public interface RenderTypeGroupResettable {
	void ephemera$reset(StagedVertexBuffer stagedBuffer, boolean canReorder);

	/**
	 * Clears all per-frame references and returns {@code true} if the backing draw lists are within
	 * the bounded pooling capacity.
	 */
	boolean ephemera$tryRelease();

	/** Drops render types that were kept while the group was built. */
	default void ephemera$forgetPrepared() {}
}
