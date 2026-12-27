package com.ephemera.mixin.client.backend;

import com.ephemera.core.render.SubmitDepth;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.MappableRingBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

/**
 * Expands per-frame {@link MappableRingBuffer}s from 3 to {@code SubmitDepth.MAX + 1} rotating
 * slots. Uniform storages rotate after the frame's submit, so a slot's fence belongs to the
 * following submit; with up to {@link SubmitDepth#MAX} submits in flight, fewer than
 * {@code MAX + 1} slots would otherwise block mid-frame in {@code currentBuffer()} on a fence the
 * GPU has not reached yet.
 *
 * <p>Large rings (the 98 MiB chunk staging buffer) rotate only when full, not per frame, and keep
 * vanilla's three slots instead of pinning another buffer of host memory.
 */
@Mixin(MappableRingBuffer.class)
abstract class MappableRingBufferDepthMixin {
	@Unique private static final int EPHEMERA$BUFFER_COUNT = SubmitDepth.MAX + 1;
	@Unique private static final int EPHEMERA$MAX_EXPANDED_BYTES = 8 << 20;

	/** Slot count chosen in the constructor; 0 only if construction never reached the arrays. */
	@Unique private int ephemera$slots;

	// <init>: the buffer and fence array sizes and the buffer creation loop.
	@ModifyConstant(method = "<init>", constant = {
		@Constant(intValue = 3, ordinal = 0),
		@Constant(intValue = 3, ordinal = 1),
		@Constant(intValue = 3, ordinal = 2)
	})
	private int ephemera$expandSlots(int vanillaCount, @Local(argsOnly = true, ordinal = 1) int size) {
		int slots = size > 0 && size <= EPHEMERA$MAX_EXPANDED_BYTES ? EPHEMERA$BUFFER_COUNT : vanillaCount;
		this.ephemera$slots = slots;
		return slots;
	}

	@ModifyConstant(method = {"rotate", "close"}, constant = @Constant(intValue = 3, ordinal = 0))
	private int ephemera$slotCount(int vanillaCount) {
		return this.ephemera$slots > 0 ? this.ephemera$slots : vanillaCount;
	}
}
