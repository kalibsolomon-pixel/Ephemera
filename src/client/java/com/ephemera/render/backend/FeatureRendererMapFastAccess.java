package com.ephemera.render.backend;

import net.minecraft.client.renderer.feature.FeatureRenderer;

/**
 * Duck access mixed into {@code FeatureRendererMap} exposing compact filtered views of only the
 * registered renderers that actually override {@code beginPrepare} or {@code finishPrepare}.
 */
public interface FeatureRendererMapFastAccess {
	Iterable<FeatureRenderer<?>> ephemera$beginPrepareValues();

	Iterable<FeatureRenderer<?>> ephemera$finishPrepareValues();
}
