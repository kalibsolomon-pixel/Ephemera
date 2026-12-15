package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.ByteBufferBuilderResultAccess;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

@Mixin(ByteBufferBuilder.Result.class)
abstract class ByteBufferBuilderResultMixin implements ByteBufferBuilderResultAccess {
	@Shadow @Final @Mutable private long offset;
	@Shadow @Final @Mutable private int size;
	@Shadow @Final @Mutable private int generation;
	@Shadow private boolean closed;
	@Shadow @Final ByteBufferBuilder this$0;

	@Unique private boolean ephemera$stagedOwned;

	@Override
	public int ephemera$validatedSize() {
		if (!((ByteBufferBuilderValidInvoker) (Object) this$0).ephemera$isValid(this.generation)) {
			throw new IllegalStateException("Buffer is no longer valid");
		}
		return this.size;
	}

	@Override
	public long ephemera$validatedAddress() {
		ByteBufferBuilderValidInvoker builder = (ByteBufferBuilderValidInvoker) (Object) this$0;
		if (!builder.ephemera$isValid(this.generation)) {
			throw new IllegalStateException("Buffer is no longer valid");
		}
		long base = builder.ephemera$pointer();
		if (base == 0L) {
			throw new IllegalStateException("Buffer is no longer valid");
		}
		return base + this.offset;
	}

	@Override
	public ByteBufferBuilder ephemera$owner() {
		return this.this$0;
	}

	@Override
	public boolean ephemera$isStagedOwned() {
		return this.ephemera$stagedOwned;
	}

	@Override
	public void ephemera$markStagedOwned() {
		this.ephemera$stagedOwned = true;
	}

	@Override
	public void ephemera$reinit(long offset, int size, int generation) {
		this.offset = offset;
		this.size = size;
		this.generation = generation;
		this.closed = false;
	}
}
