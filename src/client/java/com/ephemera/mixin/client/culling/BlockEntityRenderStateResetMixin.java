package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.RenderStatePool;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Exposes a fast setter for {@code BlockEntityRenderState#blockState} so {@link RenderStatePool} can reset it. */
@Mixin(BlockEntityRenderState.class)
abstract class BlockEntityRenderStateResetMixin implements RenderStatePool.BlockEntityStateResetAccess {
	@Shadow private BlockState blockState;

	@Override
	public void ephemera$setBlockState(BlockState state) {
		this.blockState = state;
	}
}
