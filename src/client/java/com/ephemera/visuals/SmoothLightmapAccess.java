package com.ephemera.visuals;

/**
 * Bridge between {@code GameRendererSmoothLightmapMixin} and {@code LightmapExtractorSmoothingMixin}
 * for high-refresh-rate lightmap interpolation.
 */
public interface SmoothLightmapAccess {
	void ephemera$prepareSmoothExtract(float partialTick);
}
