package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.BlockStateCullingManager;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ModelBlockRenderer.class)
public abstract class LeafBlockCullingMixin {
    @Shadow @Final private boolean cull;

    @Inject(method = "tesselateBlock", at = @At("HEAD"), cancellable = true)
    private void ephemera$enclosedLeaf(BlockQuadOutput output, float x, float y, float z, BlockAndTintGetter world,
                                       BlockPos pos, BlockState state, BlockStateModel model, long seed, CallbackInfo ci) {
        if (cull && !BlockStateCullingManager.isCompilerHandlingCheckSurrounding(world)
                && BlockStateCullingManager.enclosedLeaf(world, pos, state)) {
            ci.cancel();
        }
    }

    /**
     * Result-mode leaf-face culling: drops the per-face {@code CallbackInfoReturnable} allocation
     * from chunk meshing. {@code original && !(cull && cullFace(...))} short-circuits, so the cull
     * query only runs where vanilla would render the face — identical results to the previous
     * cancellable HEAD injection with strictly fewer {@code BlockStateCullingManager} calls.
     */
    @ModifyReturnValue(method = "shouldRenderFace", at = @At("RETURN"))
    private boolean ephemera$cullLeafFace(boolean original, BlockAndTintGetter world, BlockState state,
                                          Direction direction, BlockPos neighborPos) {
        return original && !(cull && BlockStateCullingManager.cullLeafFace(world, state, direction, neighborPos));
    }
}
