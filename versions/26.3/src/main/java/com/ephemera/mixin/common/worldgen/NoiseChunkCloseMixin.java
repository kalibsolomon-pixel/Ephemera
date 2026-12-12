package com.ephemera.mixin.common.worldgen;

import com.ephemera.engine.worldgen.SamplerContextBufferReleaser;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Captures the {@link SamplerContext} created for a {@link NoiseChunk} and releases its cached
 * {@code ScopedDensityBuffer} instances back into {@code bufferPool} at {@link NoiseChunk#close()}
 * HEAD before {@code randomState.releaseDensityBufferPool(this.bufferPool)} returns the pool to
 * {@code RandomState}.
 */
@Mixin(NoiseChunk.class)
abstract class NoiseChunkCloseMixin {
	@Unique
	private SamplerContext ephemera$samplerContext;

	@WrapOperation(
		method = "<init>",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/level/levelgen/densityfunction/SamplerContext$Builder;build()Lnet/minecraft/world/level/levelgen/densityfunction/SamplerContext;"
		)
	)
	private SamplerContext ephemera$captureSamplerContext(SamplerContext.Builder builder, Operation<SamplerContext> original) {
		SamplerContext ctx = original.call(builder);
		this.ephemera$samplerContext = ctx;
		return ctx;
	}

	@Inject(method = "close", at = @At("HEAD"))
	private void ephemera$releaseSamplerContextBuffers(CallbackInfo ci) {
		SamplerContext ctx = this.ephemera$samplerContext;
		if (ctx != null) {
			this.ephemera$samplerContext = null;
			if (ctx instanceof SamplerContextBufferReleaser releaser) {
				releaser.ephemera$releaseCachedBuffers();
			}
		}
	}
}
