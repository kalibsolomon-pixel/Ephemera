package com.ephemera.mixin.common;

import com.ephemera.engine.common.GizmosTemporaryCollectionPool;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.gizmos.GizmoCollector;
import net.minecraft.gizmos.Gizmos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Reuses pooled {@link Gizmos.TemporaryCollection} handles in {@link Gizmos#withCollector},
 * eliminating per-tick and per-frame allocations in {@code Minecraft.collectPerTickGizmos()}
 * (~1.7 MB / 6 s).
 */
@Mixin(Gizmos.class)
abstract class GizmosPoolMixin {
	@Shadow @Final private static ThreadLocal<GizmoCollector> collector;

	@WrapOperation(
		method = "withCollector",
		at = @At(value = "NEW", target = "()Lnet/minecraft/gizmos/Gizmos$TemporaryCollection;")
	)
	private static Gizmos.TemporaryCollection ephemera$borrowTemporaryCollection(
		Operation<Gizmos.TemporaryCollection> original
	) {
		Object pooled = GizmosTemporaryCollectionPool.poll();
		if (pooled instanceof GizmosTemporaryCollectionPool.PooledScope scope) {
			scope.ephemera$reinit(collector.get());
			return (Gizmos.TemporaryCollection) pooled;
		}
		return original.call();
	}
}
