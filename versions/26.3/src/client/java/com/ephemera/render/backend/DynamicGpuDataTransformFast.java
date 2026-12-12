package com.ephemera.render.backend;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import org.joml.Matrix4fc;
import org.joml.Vector3fc;
import org.joml.Vector4fc;

/**
 * Zero-allocation value-snapshotting fast path for MC 26.3 {@code DynamicGpuDataStorageMapped}
 * transform UBO writes.
 */
public interface DynamicGpuDataTransformFast {
	GpuBufferSlice ephemera$writeTransformFast(Matrix4fc modelView, Vector4fc colorModulator,
		Vector3fc modelOffset, Matrix4fc textureMatrix);
}
