package com.ephemera.mixin.client.fastwrite;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import org.joml.Quaternionf;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LivingEntityRotationTest {
	@Test
	void matchesVanillaYawAndDoesNotShareScratchWithForeignStacksOrWorkers() throws Exception {
		var mixin = new LivingEntityRotationMixin() {};
		var yaw = LivingEntityRotationMixin.class.getDeclaredMethod("ephemera$bodyYaw",
			Axis.class, float.class, net.minecraft.client.renderer.entity.state.LivingEntityRenderState.class,
			PoseStack.class, float.class, float.class);
		yaw.setAccessible(true);
		var thread = RenderSystem.class.getDeclaredField("renderThread");
		thread.setAccessible(true);
		var previous = thread.get(null);
		var stack = new PoseStack();
		try {
			thread.set(null, Thread.currentThread());
			var scratch = (Quaternionf) yaw.invoke(mixin, Axis.YP, 0f, null, stack, 0f, 1f);
			for (int i = -4096; i <= 4096; i++) {
				float degrees = i * 0.12345f;
				assertSame(scratch, yaw.invoke(mixin, Axis.YP, degrees, null, stack, 0f, 1f));
				assertEquals(Axis.YP.rotationDegrees(degrees), scratch);
			}
			assertEquals(Axis.XP.rotationDegrees(19), yaw.invoke(mixin, Axis.XP, 19f, null, stack, 0f, 1f));
			assertNotSame(scratch, yaw.invoke(mixin, Axis.YP, 10f, null, new PoseStack() {}, 0f, 1f));
			thread.set(null, null);
			assertNotSame(scratch, yaw.invoke(mixin, Axis.YP, 10f, null, stack, 0f, 1f));
		} finally {
			thread.set(null, previous);
		}
	}
}
