package com.ephemera.render.backend;

import com.mojang.blaze3d.systems.ScissorState;

/** A private render pass loan owned by one GL command encoder. */
public interface GlPassReuse {
	boolean ENABLED = Boolean.parseBoolean(System.getProperty("ephemera.gl.passPool", "true"));

	void ephemera$begin(int colors, ScissorState scissor);
	void ephemera$clear();
}
