package com.ephemera.mixin.common;

import com.ephemera.EphemeraCommon;
import com.ephemera.engine.*;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.SupportType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "net.minecraft.world.level.block.state.BlockBehaviour$BlockStateBase$Cache")
abstract class BlockStateCacheMixin implements StateCacheView {
    @Shadow @Final @Mutable private boolean[] faceSturdy;
    @Shadow @Final @Mutable public VoxelShape collisionShape;
    @Shadow @Final public boolean largeCollisionShape;
    @Shadow @Final public boolean isCollisionShapeFullBlock;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void ephemera$shareFields(CallbackInfo ci) {
        var cfg = EphemeraCommon.config();
        if (cfg.memoryCompactBlockStates) faceSturdy = StateInterning.supports(faceSturdy);
        if (cfg.memoryDeduplicateShapes) collisionShape = StateInterning.shape(collisionShape);
    }

    /**
     * Whether a face supports something depends only on the support shape, and a few hundred shapes
     * serve all 30,000 states. The answers are kept with the shape.
     */
    @WrapOperation(method = "<init>", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/block/SupportType;isSupporting(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/Direction;)Z"))
    private boolean ephemera$supports(SupportType type, BlockState state, BlockGetter level, BlockPos pos, Direction direction, Operation<Boolean> original) {
        if (type.ordinal() > 2 || !(state.getBlockSupportShape(level, pos) instanceof SupportCache shape)) return original.call(type, state, level, pos, direction);
        int bit = direction.ordinal() * 3 + type.ordinal();
        long known = shape.ephemera$supports();
        if ((known >>> bit & 1L) != 0L) return (known >>> 32 + bit & 1L) != 0L;
        boolean supports = original.call(type, state, level, pos, direction);
        shape.ephemera$setSupports(known | 1L << bit | (supports ? 1L << 32 + bit : 0L));
        return supports;
    }

    @Override
    public StateCacheKey ephemera$key() {
        return new StateCacheKey(collisionShape, faceSturdy, largeCollisionShape, isCollisionShapeFullBlock);
    }
}
