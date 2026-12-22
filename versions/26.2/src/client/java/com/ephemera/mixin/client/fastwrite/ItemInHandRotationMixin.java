package com.ephemera.mixin.client.fastwrite;

import com.ephemera.mixin.ClientMixinIntrospection;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.renderer.entity.layers.ItemInHandLayer;
import org.joml.Quaternionf;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Every held item is turned by the same two angles, each in a new quaternion. */
@Mixin(ItemInHandLayer.class)
abstract class ItemInHandRotationMixin {
	@Unique private static final Quaternionf EPHEMERA$ROTATION = new Quaternionf();
	@Unique private static int ephemera$gate = -1;

	@Redirect(method = "submitArmWithItem", at = @At(value = "INVOKE",
		target = "Lcom/mojang/math/Axis;rotationDegrees(F)Lorg/joml/Quaternionf;"), require = 0)
	private Quaternionf ephemera$reuseRotation(Axis axis, float degrees) {
		if ((axis == Axis.XP || axis == Axis.YP) && RenderSystem.isOnRenderThread()) {
			if (ephemera$gate < 0) {
				// Another mod's hook could keep the quaternion.
				ephemera$gate = ClientMixinIntrospection.hasForeignMethodHooks(PoseStack.class)
					|| ClientMixinIntrospection.hasForeignMethodHooks(PoseStack.Pose.class)
					|| ClientMixinIntrospection.hasForeignMethodHooks(Axis.class) ? 0 : 1;
			}
			if (ephemera$gate == 1) {
				float angle = degrees * ((float) Math.PI / 180.0f);
				return axis == Axis.XP ? EPHEMERA$ROTATION.rotationX(angle) : EPHEMERA$ROTATION.rotationY(angle);
			}
		}
		return axis.rotationDegrees(degrees);
	}
}
