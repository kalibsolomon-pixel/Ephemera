package com.ephemera.render.backend;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import java.nio.ByteBuffer;

/** Zero-alloc single-buffer staging upload hook on {@code VulkanTransientMemory}. */
public interface VulkanTransientMemoryFastAccess {
	GpuBufferSlice ephemera$uploadStagingSingle(ByteBuffer data, long alignment, int usage);
}
