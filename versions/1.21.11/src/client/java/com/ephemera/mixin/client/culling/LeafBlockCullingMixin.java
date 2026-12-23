package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.BlockStateCullingManager;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.List;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.model.BlockModelPart;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ModelBlockRenderer.class)
abstract class LeafBlockCullingMixin {
	@Inject(method = "tesselateBlock", at = @At("HEAD"), cancellable = true)
	private void ephemera$enclosedLeaf(BlockAndTintGetter world, List<BlockModelPart> parts, BlockState state, BlockPos pos,
			PoseStack pose, VertexConsumer output, boolean cull, int overlay, CallbackInfo ci) {
		if (cull && BlockStateCullingManager.enclosedLeaf(world, pos, state)) ci.cancel();
	}

	@ModifyReturnValue(method = "shouldRenderFace", at = @At("RETURN"))
	private static boolean ephemera$cullLeafFace(boolean original, BlockAndTintGetter world, BlockState state, boolean cull,
			Direction direction, BlockPos neighborPos) {
		return original && !(cull && BlockStateCullingManager.cullLeafFace(world, state, direction, neighborPos));
	}
}
