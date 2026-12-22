package com.ephemera.mixin.client.culling;

import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.render.culling.RenderStatePool;
import net.minecraft.client.renderer.entity.HumanoidMobRenderer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Every player and armed mob copies its armor and looks up crossbow enchantments on every frame. */
@Mixin(HumanoidMobRenderer.class)
abstract class HumanoidExtractFastMixin {
	/** Charge time without an item, or -1 until known, or -2 when another mod changes it. */
	@Unique private static int ephemera$emptyChargeTime = -1;

	@Redirect(
		method = "getEquipmentIfRenderable",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/world/item/ItemStack;copy()Lnet/minecraft/world/item/ItemStack;")
	)
	private static ItemStack ephemera$shareArmorStack(ItemStack stack) {
		return RenderStatePool.stackForState(stack);
	}

	@Redirect(
		method = "extractHumanoidRenderState",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/world/item/CrossbowItem;getChargeDuration(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/entity/LivingEntity;)I")
	)
	private static int ephemera$emptyHandChargeTime(ItemStack stack, LivingEntity entity) {
		if (!stack.isEmpty() || ephemera$emptyChargeTime == -2) {
			return CrossbowItem.getChargeDuration(stack, entity);
		}
		if (ephemera$emptyChargeTime == -1) {
			if (ClientMixinIntrospection.hasForeignMethodHooks(CrossbowItem.class)) {
				ephemera$emptyChargeTime = -2;
				return CrossbowItem.getChargeDuration(stack, entity);
			}
			ephemera$emptyChargeTime = CrossbowItem.getChargeDuration(stack, entity);
		}
		return ephemera$emptyChargeTime;
	}
}
