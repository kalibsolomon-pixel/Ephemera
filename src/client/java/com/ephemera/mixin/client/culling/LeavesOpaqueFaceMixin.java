package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.BlockStateCullingManager;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LeavesBlock.class)
public abstract class LeavesOpaqueFaceMixin {
    @Shadow private static volatile boolean cutoutLeaves;

    /**
     * Result-mode opaque-face merge: {@code original || opaqueLeafFace(...)} short-circuits on
     * vanilla's own {@code true}, so the query runs only where vanilla said {@code false} —
     * identical outcomes to the previous cancellable HEAD injection without the per-face
     * {@code CallbackInfoReturnable} allocation.
     */
    @ModifyReturnValue(method = "skipRendering", at = @At("RETURN"))
    private boolean ephemera$opaque(boolean original, BlockState state, BlockState neighbor, Direction direction) {
        return original || BlockStateCullingManager.opaqueLeafFace(cutoutLeaves, neighbor);
    }
}
