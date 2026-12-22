package com.ephemera.render.backend;

import static org.lwjgl.opengl.GL30C.*;
import static org.lwjgl.opengl.GL44C.*;

/** ARB_buffer_storage supplies persistence and coherence together. Mutable buffers lack PERSISTENT. */
public final class GlCoherentWrites {
	private static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("ephemera.gl.coherentWrites", "true"));

	private GlCoherentWrites() {}

	public static int flags(int flags) {
		return flags(flags, ENABLED);
	}

	static int flags(int flags, boolean enabled) {
		int required = GL_MAP_WRITE_BIT | GL_MAP_PERSISTENT_BIT;
		if (!enabled || (flags & (required | GL_MAP_READ_BIT)) != required) return flags;
		return (flags | GL_MAP_COHERENT_BIT) & ~GL_MAP_FLUSH_EXPLICIT_BIT;
	}
}
