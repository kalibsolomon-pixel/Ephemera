package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.ArmedHandItemAccess;
import com.ephemera.render.culling.RenderStatePool;
import com.ephemera.render.culling.SharedEmptyItemRenderState;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.entity.state.ArmedEntityRenderState;
import net.minecraft.client.renderer.item.ItemModelResolver;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Shares {@link SharedEmptyItemRenderState#INSTANCE} for {@link ArmedEntityRenderState#rightHandItemState}
 * and {@link ArmedEntityRenderState#leftHandItemState} on freshly constructed vanilla non-armor-stand
 * armed render states, skipping empty-hand {@code updateForLiving} work and lazily materializing a
 * dedicated {@link ItemStackRenderState} whenever a hand holds a non-empty item without allocating
 * MixinExtras {@code LocalRefImpl} or {@code Operation} closures.
 */
@Mixin(ArmedEntityRenderState.class)
abstract class ArmedEntityRenderStateFastMixin implements ArmedHandItemAccess {
	@Unique
	private static ArmedEntityRenderState ephemera$pendingArmedState;

	@Mutable
	@Shadow
	public ItemStackRenderState rightHandItemState;

	@Mutable
	@Shadow
	public ItemStackRenderState leftHandItemState;

	@Redirect(
		method = "<init>",
		at = @At(value = "NEW", target = "()Lnet/minecraft/client/renderer/item/ItemStackRenderState;")
	)
	private ItemStackRenderState ephemera$sharedEmptyHandItem() {
		return SharedEmptyItemRenderState.sharedOrNew(this.getClass());
	}

	@Override
	public ItemStackRenderState ephemera$ensureMutableRightHandItem() {
		ItemStackRenderState current = this.rightHandItemState;
		if (current == SharedEmptyItemRenderState.INSTANCE) {
			current = new ItemStackRenderState();
			this.rightHandItemState = current;
		}
		return current;
	}

	@Override
	public ItemStackRenderState ephemera$ensureMutableLeftHandItem() {
		ItemStackRenderState current = this.leftHandItemState;
		if (current == SharedEmptyItemRenderState.INSTANCE) {
			current = new ItemStackRenderState();
			this.leftHandItemState = current;
		}
		return current;
	}

	@Redirect(
		method = "extractArmedEntityRenderState",
		at = @At(
			value = "FIELD",
			target = "Lnet/minecraft/client/renderer/entity/state/ArmedEntityRenderState;rightHandItemState:Lnet/minecraft/client/renderer/item/ItemStackRenderState;",
			opcode = Opcodes.GETFIELD
		)
	)
	private static ItemStackRenderState ephemera$captureRightHandOwner(ArmedEntityRenderState renderState) {
		ItemStackRenderState current = renderState.rightHandItemState;
		if (current == SharedEmptyItemRenderState.INSTANCE) {
			if (RenderSystem.isOnRenderThread()) {
				ephemera$pendingArmedState = renderState;
				return current;
			}
			return ((ArmedHandItemAccess) (Object) renderState).ephemera$ensureMutableRightHandItem();
		}
		ephemera$pendingArmedState = null;
		return current;
	}

	@Redirect(
		method = "extractArmedEntityRenderState",
		at = @At(
			value = "FIELD",
			target = "Lnet/minecraft/client/renderer/entity/state/ArmedEntityRenderState;leftHandItemState:Lnet/minecraft/client/renderer/item/ItemStackRenderState;",
			opcode = Opcodes.GETFIELD
		)
	)
	private static ItemStackRenderState ephemera$captureLeftHandOwner(ArmedEntityRenderState renderState) {
		ItemStackRenderState current = renderState.leftHandItemState;
		if (current == SharedEmptyItemRenderState.INSTANCE) {
			if (RenderSystem.isOnRenderThread()) {
				ephemera$pendingArmedState = renderState;
				return current;
			}
			return ((ArmedHandItemAccess) (Object) renderState).ephemera$ensureMutableLeftHandItem();
		}
		ephemera$pendingArmedState = null;
		return current;
	}

	@Redirect(
		method = "extractArmedEntityRenderState",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/item/ItemModelResolver;updateForLiving(Lnet/minecraft/client/renderer/item/ItemStackRenderState;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;Lnet/minecraft/world/entity/LivingEntity;)V"
		)
	)
	private static void ephemera$lazyMaterializeHandItem(
		ItemModelResolver resolver,
		ItemStackRenderState target,
		ItemStack stack,
		ItemDisplayContext displayContext,
		LivingEntity entity
	) {
		ArmedEntityRenderState owner = ephemera$pendingArmedState;
		ephemera$pendingArmedState = null;
		if (target == SharedEmptyItemRenderState.INSTANCE) {
			if (stack.isEmpty()) {
				return;
			}
			if (owner != null) {
				ArmedHandItemAccess access = (ArmedHandItemAccess) (Object) owner;
				target = displayContext == ItemDisplayContext.THIRD_PERSON_RIGHT_HAND
					? access.ephemera$ensureMutableRightHandItem()
					: access.ephemera$ensureMutableLeftHandItem();
			} else {
				target = new ItemStackRenderState();
			}
		}
		resolver.updateForLiving(target, stack, displayContext, entity);
	}

	@Redirect(
		method = "extractArmedEntityRenderState",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/world/item/ItemStack;copy()Lnet/minecraft/world/item/ItemStack;")
	)
	private static ItemStack ephemera$shareHandStack(ItemStack stack) {
		return RenderStatePool.stackForState(stack);
	}
}
