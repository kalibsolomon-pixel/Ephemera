package com.ephemera.render.backend;

import java.nio.ByteBuffer;
import org.jspecify.annotations.Nullable;

/**
 * Zero-allocation persistent-mapping write hook implemented by {@code VulkanGpuBuffer$Direct}.
 * Lets hot uniform rings ({@code DynamicUniformStorage} on 26.2, {@code DynamicGpuDataStorageMapped}
 * on 26.3) write directly into the persistently mapped native memory without allocating a transient
 * {@code GpuBufferSlice$MappedView} or {@code PersistentUnmap} wrapper on every draw.
 */
public interface VulkanPersistentWriteAccess {
	/**
	 * Borrows a write-ready native-order {@link ByteBuffer} positioned at {@code 0} with limit
	 * {@code (int) length} covering {@code [offset, offset + length)}, incrementing the buffer's
	 * mapping ref-count. Returns {@code null} when the buffer is not persistently mapped or cannot
	 * satisfy the request, allowing callers to fall back to vanilla {@code slice.map(false, true)}.
	 *
	 * <p>When non-null is returned, callers MUST invoke {@link #ephemera$releasePersistentWrite()}
	 * in a {@code finally} block.
	 */
	@Nullable ByteBuffer ephemera$borrowPersistentWrite(long offset, long length);

	void ephemera$releasePersistentWrite();
}
