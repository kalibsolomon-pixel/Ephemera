package com.ephemera.render.terrain;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.opengl.GlBuffer;
import com.mojang.blaze3d.systems.RenderSystem;
import java.nio.ByteBuffer;
import org.jspecify.annotations.Nullable;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL33C;
import org.lwjgl.system.MemoryUtil;

/**
 * Writes into vertex memory the graphics card may be drawing from. Drivers from before OpenGL 4.5 can
 * stop the whole frame for such a write, or copy the entire buffer. There the data goes through a second
 * buffer that is only ever appended to, and the card copies it over in its own time. Render thread only.
 */
final class VertexStream {
	private static final int SIZE = 4 << 20;

	private static @Nullable Boolean needed;
	private static int buffer;
	private static int size;
	private static int position;

	private VertexStream() {}

	static void write(GpuBuffer target, long offset, ByteBuffer data) {
		if (!needed() || !append(((GlBuffer) target).handle, offset, data)) {
			RenderSystem.getDevice().createCommandEncoder().writeToBuffer(target.slice(offset, data.remaining()), data);
		}
	}

	/** Told apart by direct state access: Intel's last driver for the HD 4000 already has buffer storage. */
	private static boolean needed() {
		Boolean result = needed;
		if (result == null) {
			String forced = System.getProperty("ephemera.terrain.stream");
			needed = result = forced != null ? Boolean.parseBoolean(forced) : !GL.getCapabilities().GL_ARB_direct_state_access;
		}
		return result;
	}

	/** False when the driver refuses to map the buffer. */
	private static boolean append(int target, long offset, ByteBuffer data) {
		int bytes = data.remaining();
		if (buffer == 0) buffer = GL33C.glGenBuffers();
		GL33C.glBindBuffer(GL33C.GL_COPY_READ_BUFFER, buffer);
		if (position + bytes > size) {
			// New memory under the same name. The driver keeps the old one until the card has read it.
			size = Math.max(SIZE, bytes);
			position = 0;
			GL33C.glBufferData(GL33C.GL_COPY_READ_BUFFER, size, GL33C.GL_STREAM_DRAW);
		}
		// Nothing was written here since the memory was new, so there is nothing to wait for.
		long address = GL33C.nglMapBufferRange(GL33C.GL_COPY_READ_BUFFER, position, bytes,
			GL33C.GL_MAP_WRITE_BIT | GL33C.GL_MAP_UNSYNCHRONIZED_BIT | GL33C.GL_MAP_INVALIDATE_RANGE_BIT);
		boolean written = address != 0L;
		if (written) {
			MemoryUtil.memCopy(MemoryUtil.memAddress(data), address, bytes);
			written = GL33C.glUnmapBuffer(GL33C.GL_COPY_READ_BUFFER);
		}
		if (written) {
			GL33C.glBindBuffer(GL33C.GL_COPY_WRITE_BUFFER, target);
			GL33C.glCopyBufferSubData(GL33C.GL_COPY_READ_BUFFER, GL33C.GL_COPY_WRITE_BUFFER, position, offset, bytes);
			position += bytes + 63 & ~63;
		} else {
			// The game checks for errors after its own calls and would blame them.
			GL33C.glGetError();
			size = 0;
		}
		// The game leaves both empty too. Drivers this old cannot always be asked what was bound.
		GL33C.glBindBuffer(GL33C.GL_COPY_READ_BUFFER, 0);
		GL33C.glBindBuffer(GL33C.GL_COPY_WRITE_BUFFER, 0);
		return written;
	}
}
