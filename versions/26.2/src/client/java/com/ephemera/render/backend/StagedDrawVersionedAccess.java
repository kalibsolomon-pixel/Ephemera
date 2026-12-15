package com.ephemera.render.backend;

import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.vertex.VertexFormat;

/**
 * Versioned duck interface mixed into {@code StagedVertexBuffer$Draw} so pooled draw objects can
 * rebind their {@link VertexFormat} and {@link PrimitiveTopology} without reflection across both
 * MC 26.2 and MC 26.3.
 */
public interface StagedDrawVersionedAccess {
	void ephemera$setFormatAndTopology(VertexFormat format, PrimitiveTopology topology);

	void ephemera$clearFormatAndTopology();
}
