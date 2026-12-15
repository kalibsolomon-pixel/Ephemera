package com.ephemera.mixin.common;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.lighting.FastLightQueue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.longs.*;
import net.minecraft.world.level.lighting.LightEngine;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;

@Mixin(LightEngine.class)
abstract class LightWorkMixin {
    @Shadow @Final private LongArrayFIFOQueue increaseQueue;
    @Unique private final FastLightQueue ephemera$up = EphemeraCommon.config().engineFastLighting ? new FastLightQueue() : null;
    @Unique private final FastLightQueue ephemera$down = ephemera$up == null ? null : new FastLightQueue();

    @Unique private FastLightQueue ephemera$queue(LongArrayFIFOQueue queue) {
        return queue == increaseQueue ? ephemera$up : ephemera$down;
    }

    @WrapOperation(method = {"enqueueIncrease", "enqueueDecrease"}, at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/longs/LongArrayFIFOQueue;enqueue(J)V"))
    private void ephemera$enqueue(LongArrayFIFOQueue queue, long word, Operation<Void> original) {
        if (ephemera$up == null) original.call(queue, word);
        else ephemera$queue(queue).add(word);
    }

    @WrapOperation(method = {"propagateIncreases", "propagateDecreases"}, at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/longs/LongArrayFIFOQueue;dequeueLong()J"))
    private long ephemera$dequeue(LongArrayFIFOQueue queue, Operation<Long> original) {
        return ephemera$up == null ? original.call(queue) : ephemera$queue(queue).remove();
    }

    @WrapOperation(method = {"propagateIncreases", "propagateDecreases", "hasLightWork"}, at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/longs/LongArrayFIFOQueue;isEmpty()Z"))
    private boolean ephemera$isEmpty(LongArrayFIFOQueue queue, Operation<Boolean> original) {
        return ephemera$up == null ? original.call(queue) : ephemera$queue(queue).isEmpty();
    }

    @ModifyConstant(method = "runLightUpdates", constant = @Constant(intValue = 512))
    private int ephemera$retainSmallBursts(int original) {
        return EphemeraCommon.config().engineFastLighting ? 2048 : original;
    }

    @Redirect(
        method = "runLightUpdates",
        at = @At(
            value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/longs/LongOpenHashSet;iterator()Lit/unimi/dsi/fastutil/longs/LongIterator;"
        )
    )
    private LongIterator ephemera$skipEmptyBlockNodesIterator(LongOpenHashSet set) {
        return set.isEmpty() ? LongIterators.EMPTY_ITERATOR : set.iterator();
    }

    @Redirect(
        method = "runLightUpdates",
        at = @At(
            value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/longs/LongOpenHashSet;clear()V"
        )
    )
    private void ephemera$skipEmptyBlockNodesClear(LongOpenHashSet set) {
        if (!set.isEmpty()) {
            set.clear();
        }
    }
}
