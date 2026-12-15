package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.LivingHeadItemAccess;
import com.ephemera.render.culling.SharedEmptyItemRenderState;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Shares an immutable empty {@link ItemStackRenderState} for {@link LivingEntityRenderState#headItem}
 * across vanilla non-armor-stand living render states (~3 MB/6 s saved in dense crowds) and
 * materializes a dedicated mutable instance on demand when a non-empty custom head item is worn.
 */
@Mixin(LivingEntityRenderState.class)
abstract class LivingEntityRenderStateHeadMixin implements LivingHeadItemAccess {
	@Mutable
	@Shadow
	public ItemStackRenderState headItem;

	@Redirect(
		method = "<init>",
		at = @At(value = "NEW", target = "()Lnet/minecraft/client/renderer/item/ItemStackRenderState;")
	)
	private ItemStackRenderState ephemera$sharedEmptyHeadItem() {
		return SharedEmptyItemRenderState.sharedOrNew(this.getClass());
	}

	@Override
	public ItemStackRenderState ephemera$ensureMutableHeadItem() {
		ItemStackRenderState current = this.headItem;
		if (current == SharedEmptyItemRenderState.INSTANCE) {
			current = new ItemStackRenderState();
			this.headItem = current;
		}
		return current;
	}
}
