package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.ByteBufferBuilderPoolAccess;
import com.ephemera.render.backend.ByteBufferBuilderResultAccess;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import java.util.Arrays;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Per-{@link ByteBufferBuilder} pool of up to 256 {@link ByteBufferBuilder.Result} slices used
 * strictly by {@code StagedVertexBuffer.finishLastVertexBuilder()} on the render thread. External
 * {@link ByteBufferBuilder#build()} callers are never pooled or aliased.
 */
@Mixin(ByteBufferBuilder.class)
abstract class ByteBufferBuilderResultPoolMixin implements ByteBufferBuilderPoolAccess {
	@Unique private static final int EPHEMERA$MAX_POOLED_RESULTS = 256;

	@Shadow private long pointer;
	@Shadow private long writeOffset;
	@Shadow private long nextResultOffset;
	@Shadow private int resultCount;
	@Shadow private int generation;

	@Shadow private void checkOpen() { throw new AssertionError(); }
	@Shadow public abstract ByteBufferBuilder.Result build();

	@Unique private ByteBufferBuilder.Result[] ephemera$resultPool;
	@Unique private int ephemera$resultPoolCount;

	@Override
	public ByteBufferBuilder.Result ephemera$buildStagedResult() {
		if (this.ephemera$resultPoolCount > 0) {
			this.checkOpen();
			long start = this.nextResultOffset;
			long length = this.writeOffset - start;
			if (length == 0L) {
				return null;
			}
			if (length > Integer.MAX_VALUE) {
				throw new IllegalStateException("Maximum capacity of ByteBuffer exceeded (" + length + ")");
			}
			this.nextResultOffset = this.writeOffset;
			this.resultCount++;
			int idx = --this.ephemera$resultPoolCount;
			ByteBufferBuilder.Result reused = this.ephemera$resultPool[idx];
			this.ephemera$resultPool[idx] = null;
			((ByteBufferBuilderResultAccess) (Object) reused).ephemera$reinit(start, (int) length, this.generation);
			return reused;
		}
		ByteBufferBuilder.Result fresh = this.build();
		if (fresh != null && fresh instanceof ByteBufferBuilderResultAccess access) {
			access.ephemera$markStagedOwned();
		}
		return fresh;
	}

	@Override
	public void ephemera$recycleStagedResult(ByteBufferBuilder.Result result) {
		if (result == null || this.pointer == 0L || this.ephemera$resultPoolCount >= EPHEMERA$MAX_POOLED_RESULTS) {
			return;
		}
		if (this.ephemera$resultPool == null) {
			this.ephemera$resultPool = new ByteBufferBuilder.Result[32];
		} else if (this.ephemera$resultPoolCount == this.ephemera$resultPool.length) {
			int nextLen = Math.min(EPHEMERA$MAX_POOLED_RESULTS, this.ephemera$resultPool.length << 1);
			this.ephemera$resultPool = Arrays.copyOf(this.ephemera$resultPool, nextLen);
		}
		this.ephemera$resultPool[this.ephemera$resultPoolCount++] = result;
	}

	@Inject(method = "close", at = @At("HEAD"))
	private void ephemera$clearResultPoolOnClose(CallbackInfo ci) {
		if (this.ephemera$resultPool != null) {
			Arrays.fill(this.ephemera$resultPool, 0, this.ephemera$resultPoolCount, null);
			this.ephemera$resultPool = null;
			this.ephemera$resultPoolCount = 0;
		}
	}
}
