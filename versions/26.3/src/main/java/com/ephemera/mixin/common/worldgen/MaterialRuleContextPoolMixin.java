package com.ephemera.mixin.common.worldgen;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.ArrayList;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces unpooled per-chunk {@link DensityBuffer#createUnpooled(int)} allocations inside
 * {@link MaterialRuleContext} (~819 MB / 26s during chunk flight) with a per-thread
 * {@link DensityBufferPool}. {@code MaterialRuleContext} is instantiated exclusively inside
 * {@code MaterialSystem#buildSurface} and {@code MaterialSystem#topMaterial}, which never escape
 * that single-threaded chunk call; any buffers acquired for the previous context on the same
 * worker thread are returned to the thread's pool at the start of the next
 * {@code MaterialRuleContext} construction.
 *
 * <p>Verified against MC 26.3 bytecode — recycling on {@code <init>} cannot close a live buffer:
 * <ul>
 *   <li>Contexts never nest: {@code topMaterial} is invoked only from
 *       {@code NoiseBasedChunkGenerator} carving ({@code lambda$applyCarvingMask$0}), while
 *       {@code buildSurface} runs as a later chunk step; neither calls the other, and rule
 *       evaluation never constructs contexts. Context lifetimes are strictly sequential per
 *       worker thread, so the next {@code <init>} always runs after the previous context is done
 *       with its buffers.</li>
 *   <li>Vanilla never closes the buffer: {@code getDensitiesInChunk}'s buffer escapes into the
 *       returned {@code DensityGetter} lambda and is simply GC'd, so the deferred close here is
 *       the only return path to the pool (not a double release).</li>
 *   <li>{@code ScopedDensityBuffer.close()} is idempotent ({@code closed} flag early-return), so
 *       even a hypothetical vanilla-side close cannot double-release into the pool, and
 *       {@code DensityBufferPool.acquire} only restores {@code closed} buffers.</li>
 *   <li>An exception aborting a chunk build leaves the buffers in the active list; the next
 *       {@code MaterialRuleContext} on that thread closes them before acquiring fresh ones.</li>
 * </ul>
 */
@Mixin(MaterialRuleContext.class)
abstract class MaterialRuleContextPoolMixin {
	@Unique
	private static final int EPHEMERA$MAX_POOLED_FLOATS = 131_072;

	@Unique
	private static final ThreadLocal<DensityBufferPool> EPHEMERA$THREAD_POOL =
		ThreadLocal.withInitial(() -> new DensityBufferPool(64));

	@Unique
	private static final ThreadLocal<ArrayList<ScopedDensityBuffer>> EPHEMERA$THREAD_ACTIVE =
		ThreadLocal.withInitial(() -> new ArrayList<>(4));

	@Inject(method = "<init>", at = @At("HEAD"))
	private static void ephemera$recyclePreviousSurfaceBuffers(CallbackInfo ci) {
		ArrayList<ScopedDensityBuffer> active = EPHEMERA$THREAD_ACTIVE.get();
		for (int i = active.size() - 1; i >= 0; i--) {
			active.get(i).close();
		}
		active.clear();
	}

	@WrapOperation(
		method = {"getDensitiesInChunk", "getMinSurfaceLevel"},
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/level/levelgen/densityfunction/DensityBuffer;createUnpooled(I)Lnet/minecraft/world/level/levelgen/densityfunction/DensityBuffer;"
		)
	)
	private DensityBuffer ephemera$acquirePooledSurfaceBuffer(int size, Operation<DensityBuffer> original) {
		if (size <= 0 || size > EPHEMERA$MAX_POOLED_FLOATS) {
			return original.call(size);
		}
		ArrayList<ScopedDensityBuffer> active = EPHEMERA$THREAD_ACTIVE.get();
		if (active.size() >= 8) {
			return original.call(size);
		}
		ScopedDensityBuffer buf = EPHEMERA$THREAD_POOL.get().acquire(size);
		active.add(buf);
		return buf;
	}
}
