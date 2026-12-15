package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.LivingHeadItemAccess;
import com.ephemera.render.culling.SharedEmptyItemRenderState;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.renderer.item.ItemModelResolver;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Pairs with {@link LivingEntityRenderStateHeadMixin}: skips no-op {@code headItem.clear()} and
 * empty-stack {@code ItemModelResolver.updateForLiving} calls on the shared empty sentinel, and
 * materializes a fresh mutable {@link ItemStackRenderState} before resolving any non-empty custom
 * head item. Uses plain {@code @Redirect} hooks rather than MixinExtras {@code @Local}/{@code @WrapOperation}
 * so zero {@code LocalRefImpl} or {@code Operation} closures allocate per extracted entity.
 */
@Mixin(LivingEntityRenderer.class)
abstract class LivingEntityRendererHeadFastMixin {
	@Unique
	private static LivingEntityRenderState ephemera$pendingHeadState;

	@Redirect(
		method = "extractRenderState(Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;F)V",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/item/ItemStackRenderState;clear()V")
	)
	private void ephemera$skipClearOnSharedEmptyHead(ItemStackRenderState state) {
		if (state != SharedEmptyItemRenderState.INSTANCE) {
			state.clear();
		}
	}

	@Redirect(
		method = "extractRenderState(Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;F)V",
		at = @At(
			value = "FIELD",
			target = "Lnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;headItem:Lnet/minecraft/client/renderer/item/ItemStackRenderState;",
			opcode = Opcodes.GETFIELD,
			ordinal = 1
		)
	)
	private ItemStackRenderState ephemera$captureHeadStateOwner(LivingEntityRenderState renderState) {
		ItemStackRenderState current = renderState.headItem;
		if (current == SharedEmptyItemRenderState.INSTANCE) {
			if (RenderSystem.isOnRenderThread()) {
				ephemera$pendingHeadState = renderState;
				return current;
			}
			return ((LivingHeadItemAccess) renderState).ephemera$ensureMutableHeadItem();
		}
		ephemera$pendingHeadState = null;
		return current;
	}

	@Redirect(
		method = "extractRenderState(Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;F)V",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/item/ItemModelResolver;updateForLiving(Lnet/minecraft/client/renderer/item/ItemStackRenderState;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;Lnet/minecraft/world/entity/LivingEntity;)V"
		)
	)
	private void ephemera$lazyMaterializeHeadItem(
		ItemModelResolver resolver,
		ItemStackRenderState target,
		ItemStack stack,
		ItemDisplayContext displayContext,
		LivingEntity entity
	) {
		LivingEntityRenderState owner = ephemera$pendingHeadState;
		ephemera$pendingHeadState = null;
		if (target == SharedEmptyItemRenderState.INSTANCE) {
			if (stack.isEmpty()) {
				return;
			}
			target = owner != null
				? ((LivingHeadItemAccess) owner).ephemera$ensureMutableHeadItem()
				: new ItemStackRenderState();
		}
		resolver.updateForLiving(target, stack, displayContext, entity);
	}
}
