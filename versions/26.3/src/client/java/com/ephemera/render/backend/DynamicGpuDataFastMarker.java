package com.ephemera.render.backend;

/**
 * Marker interface on MC 26.3 {@code DynamicGpuData} proving {@code writeTransform(...)} snapshots
 * matrix/vector values by copy rather than retaining caller references in {@code lastData}.
 */
public interface DynamicGpuDataFastMarker {
	boolean ephemera$snapshotsByValue();
}
