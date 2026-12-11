package com.ephemera.visuals;

/** Access bridge for smooth sub-tick underwater vision interpolation on {@code LocalPlayer}. */
public interface SmoothWaterVisionAccess {
	float ephemera$smoothWaterVision(float partialTick);
}
