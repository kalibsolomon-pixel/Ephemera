package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.RenderStatePool;
import it.unimi.dsi.fastutil.objects.Reference2ByteOpenHashMap;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Reuses verified vanilla {@link BlockEntityRenderState} instances (chests, beds) from
 * {@link RenderStatePool} during {@code LevelExtractor} block-entity extraction.
 */
@Mixin(BlockEntityRenderDispatcher.class)
abstract class BlockEntityRenderDispatcherPoolMixin {
	@Unique private final Reference2ByteOpenHashMap<BlockEntityRenderer<?, ?>> ephemera$slots = new Reference2ByteOpenHashMap<>();
	@Unique private BlockEntityRenderer<?, ?> ephemera$lastRenderer;
	@Unique private byte ephemera$lastSlot = -1;

	@Inject(method = "onResourceManagerReload", at = @At("HEAD"))
	private void ephemera$clearRendererSlots(CallbackInfo ci) {
		ephemera$lastRenderer = null;
		ephemera$lastSlot = -1;
		ephemera$slots.clear();
	}

	@Redirect(
		method = "tryExtractRenderState",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderer;createRenderState()Lnet/minecraft/client/renderer/blockentity/state/BlockEntityRenderState;"
		)
	)
	private BlockEntityRenderState ephemera$borrowOrCreateBeState(BlockEntityRenderer<?, ?> renderer) {
		if (!RenderStatePool.isBlockEntityExtractActive()) {
			return renderer.createRenderState();
		}
		byte slot = ephemera$lastSlot;
		if (renderer != ephemera$lastRenderer) {
			slot = ephemera$slots.getOrDefault(renderer, (byte) -2);
			if (slot == -2) {
				BlockEntityRenderState created = renderer.createRenderState();
				if (created != null) {
					slot = RenderStatePool.resolveBlockEntityPoolSlot(renderer.getClass(), created.getClass());
					ephemera$slots.put(renderer, slot);
					ephemera$lastRenderer = renderer;
					ephemera$lastSlot = slot;
				}
				return created;
			}
			ephemera$lastRenderer = renderer;
			ephemera$lastSlot = slot;
		}
		BlockEntityRenderState pooled = slot >= 0 ? RenderStatePool.borrowBlockEntity(slot) : null;
		return pooled != null ? pooled : renderer.createRenderState();
	}
}
