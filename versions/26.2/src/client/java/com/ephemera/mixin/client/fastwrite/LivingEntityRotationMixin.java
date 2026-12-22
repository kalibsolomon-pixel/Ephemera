package com.ephemera.mixin.client.fastwrite;

import com.ephemera.mixin.ClientMixinIntrospection;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** In 26.2 each body yaw creates a quaternion that the next mulPose immediately consumes. */
@Mixin(LivingEntityRenderer.class)
abstract class LivingEntityRotationMixin {
	@Unique private Quaternionf ephemera$yaw;
	@Unique private boolean ephemera$checkedYaw;

	@Redirect(method = "setupRotations", at = @At(value = "INVOKE",
		target = "Lcom/mojang/math/Axis;rotationDegrees(F)Lorg/joml/Quaternionf;", ordinal = 0), require = 0)
	private Quaternionf ephemera$bodyYaw(Axis axis, float degrees, LivingEntityRenderState state,
			PoseStack stack, float bodyYaw, float scale) {
		if (axis != Axis.YP || stack.getClass() != PoseStack.class || !RenderSystem.isOnRenderThread()) {
			return axis.rotationDegrees(degrees);
		}
		if (!ephemera$checkedYaw) {
			ephemera$checkedYaw = true;
			// A foreign consumer could retain the quaternion past mulPose.
			if (!ClientMixinIntrospection.hasForeignMethodHooks(LivingEntityRenderer.class)
					&& !ClientMixinIntrospection.hasForeignMethodHooks(PoseStack.class)
					&& !ClientMixinIntrospection.hasForeignMethodHooks(PoseStack.Pose.class)
					&& !ClientMixinIntrospection.hasForeignMethodHooks(Axis.class)) {
				ephemera$yaw = new Quaternionf();
			}
		}
		return ephemera$yaw == null ? axis.rotationDegrees(degrees)
			: ephemera$yaw.rotationY(degrees * ((float) Math.PI / 180.0f));
	}
}
