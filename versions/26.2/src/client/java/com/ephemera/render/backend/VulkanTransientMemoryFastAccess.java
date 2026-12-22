package com.ephemera.render.backend;

import com.mojang.blaze3d.buffers.GpuBufferSlice;
import java.nio.ByteBuffer;

/** Zero-alloc single-buffer staging upload hook on {@code VulkanTransientMemory}. */
public interface VulkanTransientMemoryFastAccess {
	GpuBufferSlice ephemera$uploadStagingSingle(ByteBuffer data, long alignment, int usage);

	/**
	 * Copies {@code data} into this submit's staging memory for a raw {@code vkCmdCopyBuffer}.
	 * Writes the staging {@code VkBuffer} and byte offset into {@code bufferAndOffset} and returns
	 * false if the caller must fall back to {@link #ephemera$uploadStagingSingle}. Skips the
	 * buffer, view and slice wrappers vanilla builds for every staged upload.
	 */
	boolean ephemera$stageForCopy(ByteBuffer data, long alignment, long[] bufferAndOffset);
}
