package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.ByteBufferBuilderResultAccess;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(ByteBufferBuilder.Result.class)
abstract class ByteBufferBuilderResultMixin implements ByteBufferBuilderResultAccess {
	@Shadow @Final private int size;
	@Shadow @Final private int generation;
	@Shadow @Final ByteBufferBuilder this$0;

	@Override
	public int ephemera$validatedSize() {
		if (!((ByteBufferBuilderValidInvoker) (Object) this$0).ephemera$isValid(this.generation)) {
			throw new IllegalStateException("Buffer is no longer valid");
		}
		return this.size;
	}
}
