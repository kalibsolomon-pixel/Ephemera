package com.ephemera.render.culling;

import net.minecraft.client.renderer.entity.state.ArmedEntityRenderState;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.item.SwingAnimationType;

/** Arm swing fields, which Minecraft versions name differently, back to their defaults. */
final class SwingStateReset {
	private SwingStateReset() {}

	static void reset(ArmedEntityRenderState s) {
		s.attackArm = HumanoidArm.RIGHT;
		s.swingAnimationType = SwingAnimationType.WHACK;
		s.attackTime = 0.0f;
	}
}
