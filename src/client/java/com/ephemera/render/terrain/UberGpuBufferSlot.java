package com.ephemera.render.terrain;

/**
 * Duck interface mixed into {@code UberGpuBuffer}. A section dispatcher tags each of its
 * six uber buffers (vertex/index per layer) with a slot and its epoch so allocation
 * changes can be mirrored straight onto the owning {@link SectionMeshRenderCache}.
 */
public interface UberGpuBufferSlot {
	/** Tags this buffer with slot index 0..5 (-1 when it is not a terrain section buffer) and its dispatcher epoch. */
	void ephemera$assignSlot(int slot, int epoch);
}
