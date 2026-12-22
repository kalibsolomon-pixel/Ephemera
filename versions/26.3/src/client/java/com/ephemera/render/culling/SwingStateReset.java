package com.ephemera.render.culling;

import net.minecraft.client.renderer.entity.state.ArmedEntityRenderState;

/** Arm swing fields, which Minecraft versions name differently, back to their defaults. */
final class SwingStateReset {
	private SwingStateReset() {}

	static void reset(ArmedEntityRenderState s) {
		s.currentSwing = null;
		s.swingAnimation = 0.0f;
	}
}
