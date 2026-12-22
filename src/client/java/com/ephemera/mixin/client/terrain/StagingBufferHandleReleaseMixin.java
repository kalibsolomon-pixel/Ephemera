package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.SlabStagingBuffer;
import com.mojang.blaze3d.vertex.StagingBuffer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Hands a closed staging handle back to its slab. Runs only on the first close of a handle. */
@Mixin(StagingBuffer.BufferHandle.class)
abstract class StagingBufferHandleReleaseMixin {
	@Shadow @Final private int offset;
	@Shadow @Final private int size;
	@Shadow @Final StagingBuffer this$0;

	@Inject(method = "close", at = @At(value = "FIELD", opcode = org.objectweb.asm.Opcodes.PUTFIELD,
		target = "Lcom/mojang/blaze3d/vertex/StagingBuffer;usedBufferCount:I", shift = At.Shift.AFTER))
	private void ephemera$releaseSlab(CallbackInfo ci) {
		if (this$0 instanceof SlabStagingBuffer slabs) {
			slabs.release(offset, size);
		}
	}
}
