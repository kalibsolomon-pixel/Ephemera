package com.ephemera.mixin.client.model;

import com.ephemera.render.model.PlainBlockModel;
import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.model.BlockDisplayContext;
import net.minecraft.client.renderer.block.model.BlockStateModelWrapper;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Collects a block's baked quads once instead of building, copying and dropping the same mesh for
 * every block display in every frame. A resource reload makes new wrappers, so nothing goes stale.
 */
@Mixin(BlockStateModelWrapper.class)
abstract class BlockStateModelWrapperPlainMixin {
	@Shadow @Final private BlockStateModel model;
	@Shadow @Final private Matrix4fc transformation;

	@Unique private @Nullable PlainBlockModel ephemera$plain;
	@Unique private @Nullable BlockState ephemera$plainState;
	@Unique private long ephemera$plainSeed;

	@Shadow
	private void updateTints(BlockModelRenderState renderState, BlockState blockState) {
		throw new AssertionError();
	}

	@Inject(method = "update", at = @At("HEAD"), cancellable = true)
	private void ephemera$showPlain(BlockModelRenderState output, BlockState blockState, BlockDisplayContext context, long seed, CallbackInfo ci) {
		if (blockState != this.ephemera$plainState || seed != this.ephemera$plainSeed) {
			this.ephemera$plain = PlainBlockModel.of(this.model, output.scratchRandomSource(seed));
			this.ephemera$plainState = blockState;
			this.ephemera$plainSeed = seed;
		}
		PlainBlockModel plain = this.ephemera$plain;
		if (plain != null && (Object) output instanceof PlainBlockModel.Target target) {
			target.ephemera$showPlain(this.transformation, plain);
			this.updateTints(output, blockState);
			ci.cancel();
		}
	}
}
