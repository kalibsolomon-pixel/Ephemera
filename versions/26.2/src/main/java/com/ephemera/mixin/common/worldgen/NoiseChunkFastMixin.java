package com.ephemera.mixin.common.worldgen;

import com.ephemera.engine.worldgen.ChunkDensityMapper;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseRouter;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Caches {@link NoiseChunk}'s {@code interpolators} list as a flat array and caches the
 * {@code this::wrapNew} method reference so chunk noise fill never allocates {@code ArrayList$Itr}
 * objects or per-call {@code NoiseChunk$$Lambda} closures (~220 MB across worldgen). Falls back
 * transparently to vanilla iteration if companion {@link NoiseInterpolatorAccess} is absent.
 */
@Mixin(NoiseChunk.class)
abstract class NoiseChunkFastMixin {
	@Shadow @Final private List<NoiseChunk.NoiseInterpolator> interpolators;
	@Shadow @Final private Map<DensityFunction, DensityFunction> wrapped;

	@Shadow
	private DensityFunction wrapNew(DensityFunction function) {
		throw new AssertionError();
	}

	@Unique private NoiseInterpolatorAccess[] ephemera$interps;
	@Unique private int ephemera$interpsListSize = -1;
	@Unique private final Function<DensityFunction, DensityFunction> ephemera$wrapFn = this::wrapNew;

	@Redirect(method = "<init>", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/level/levelgen/NoiseRouter;mapAll(Lnet/minecraft/world/level/levelgen/DensityFunction$Visitor;)Lnet/minecraft/world/level/levelgen/NoiseRouter;"),
		require = 0)
	private NoiseRouter ephemera$wrapRouter(NoiseRouter router, DensityFunction.Visitor wrap) {
		return new ChunkDensityMapper(wrap).map(router);
	}

	/**
	 * @author Ephemera
	 * @reason Reuses a cached method-reference field instead of allocating a capturing lambda per wrap() call.
	 */
	@Overwrite
	protected DensityFunction wrap(DensityFunction function) {
		return this.wrapped.computeIfAbsent(function, this.ephemera$wrapFn);
	}

	@Inject(method = "<init>", at = @At("TAIL"))
	private void ephemera$snapshotInterpolators(CallbackInfo ci) {
		ephemera$refreshInterps();
	}

	@Unique
	private NoiseInterpolatorAccess[] ephemera$interps() {
		int size = this.interpolators.size();
		if (this.ephemera$interpsListSize != size) {
			return ephemera$refreshInterps();
		}
		return this.ephemera$interps;
	}

	@Unique
	private NoiseInterpolatorAccess[] ephemera$refreshInterps() {
		List<NoiseChunk.NoiseInterpolator> list = this.interpolators;
		int n = list.size();
		NoiseInterpolatorAccess[] arr = new NoiseInterpolatorAccess[n];
		for (int i = 0; i < n; i++) {
			Object elem = list.get(i);
			if (!(elem instanceof NoiseInterpolatorAccess access)) {
				this.ephemera$interps = null;
				this.ephemera$interpsListSize = n;
				return null;
			}
			arr[i] = access;
		}
		this.ephemera$interps = arr;
		this.ephemera$interpsListSize = n;
		return arr;
	}

	@WrapOperation(
		method = "updateForY",
		at = @At(value = "INVOKE", target = "Ljava/util/List;iterator()Ljava/util/Iterator;")
	)
	private Iterator<NoiseChunk.NoiseInterpolator> ephemera$fastUpdateForY(
		List<NoiseChunk.NoiseInterpolator> list,
		Operation<Iterator<NoiseChunk.NoiseInterpolator>> original,
		@Local(argsOnly = true) double delta
	) {
		NoiseInterpolatorAccess[] arr = ephemera$interps();
		if (arr == null) {
			return original.call(list);
		}
		for (int i = 0, n = arr.length; i < n; i++) {
			arr[i].ephemera$updateForY(delta);
		}
		return Collections.emptyIterator();
	}

	@WrapOperation(
		method = "updateForX",
		at = @At(value = "INVOKE", target = "Ljava/util/List;iterator()Ljava/util/Iterator;")
	)
	private Iterator<NoiseChunk.NoiseInterpolator> ephemera$fastUpdateForX(
		List<NoiseChunk.NoiseInterpolator> list,
		Operation<Iterator<NoiseChunk.NoiseInterpolator>> original,
		@Local(argsOnly = true) double delta
	) {
		NoiseInterpolatorAccess[] arr = ephemera$interps();
		if (arr == null) {
			return original.call(list);
		}
		for (int i = 0, n = arr.length; i < n; i++) {
			arr[i].ephemera$updateForX(delta);
		}
		return Collections.emptyIterator();
	}

	@WrapOperation(
		method = "updateForZ",
		at = @At(value = "INVOKE", target = "Ljava/util/List;iterator()Ljava/util/Iterator;")
	)
	private Iterator<NoiseChunk.NoiseInterpolator> ephemera$fastUpdateForZ(
		List<NoiseChunk.NoiseInterpolator> list,
		Operation<Iterator<NoiseChunk.NoiseInterpolator>> original,
		@Local(argsOnly = true) double delta
	) {
		NoiseInterpolatorAccess[] arr = ephemera$interps();
		if (arr == null) {
			return original.call(list);
		}
		for (int i = 0, n = arr.length; i < n; i++) {
			arr[i].ephemera$updateForZ(delta);
		}
		return Collections.emptyIterator();
	}

	@WrapOperation(
		method = "swapSlices",
		at = @At(value = "INVOKE", target = "Ljava/util/List;forEach(Ljava/util/function/Consumer;)V")
	)
	private void ephemera$fastSwapSlices(
		List<NoiseChunk.NoiseInterpolator> list,
		Consumer<? super NoiseChunk.NoiseInterpolator> action,
		Operation<Void> original
	) {
		NoiseInterpolatorAccess[] arr = ephemera$interps();
		if (arr == null) {
			original.call(list, action);
			return;
		}
		for (int i = 0, n = arr.length; i < n; i++) {
			arr[i].ephemera$swapSlices();
		}
	}
}
