package com.ephemera.render.backend;

import com.mojang.blaze3d.opengl.GlCommandEncoder;
import com.mojang.blaze3d.opengl.GlDevice;
import com.mojang.blaze3d.opengl.GlRenderPass;
import com.mojang.blaze3d.systems.ScissorState;

/**
 * Bridge between MC 26.2 {@link GlCommandEncoder} and {@link GlRenderPass} allowing one closed
 * {@code GlRenderPass} (with its pooled maps, dirty set, vertex buffer array, and scissor state
 * already attached) to be parked on its encoder and reinitialized in place on the next
 * non-overlapping pass, eliminating per-pass {@code GlRenderPass} allocations and pool shuffles.
 */
public interface GlRenderPassBridge {
	/** Only the private backend is reusable. Public AutoCloseable handles must stay closed. */
	boolean POOL_ENABLED = Boolean.parseBoolean(System.getProperty("ephemera.gl.passPool", "true"));

	interface EncoderPool {
		boolean ephemera$parkRenderPass(GlRenderPass pass);
	}

	boolean ephemera$tryParkForReuse();

	boolean ephemera$tryReinit(
		GlCommandEncoder encoder,
		GlDevice device,
		boolean hasDepthTexture,
		int colorAttachmentCount,
		ScissorState defaultScissorState
	);
}
