package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.RenderThreadListPool;
import java.util.Map;
import java.util.function.Function;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Takes {@code FeatureRenderDispatcher$PhaseSubmitGrouper}'s missing per-phase and per-feature
 * group lists from {@link RenderThreadListPool} instead of {@code new ArrayList()}.
 *
 * <p>In MC 26.2 and 26.3 the constructor and {@code addOrExtendGroup} each call
 * {@code computeIfAbsent} on a {@code PreparedFrame} map with a non-capturing lambda that only
 * returns {@code new ArrayList()}. The replacement does the same get-then-put with a borrowed
 * (always empty) list; lists dropped by {@code PreparedFrame.close()} come back through
 * {@link PreparedFrameListRecycleMixin}.
 */
@Mixin(targets = "net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PhaseSubmitGrouper")
abstract class PhaseSubmitGrouperPoolMixin {
	@Redirect(
		method = "<init>",
		at = @At(value = "INVOKE", target = "Ljava/util/Map;computeIfAbsent(Ljava/lang/Object;Ljava/util/function/Function;)Ljava/lang/Object;"),
		require = 1
	)
	private static Object ephemera$pooledPhaseList(Map<Object, Object> groupsByPhase, Object phase, Function<Object, Object> vanilla) {
		return ephemera$getOrBorrow(groupsByPhase, phase, vanilla);
	}

	@Redirect(
		method = "addOrExtendGroup",
		at = @At(value = "INVOKE", target = "Ljava/util/Map;computeIfAbsent(Ljava/lang/Object;Ljava/util/function/Function;)Ljava/lang/Object;"),
		require = 1
	)
	private static Object ephemera$pooledFeatureList(Map<Object, Object> groupsByFeature, Object featureType, Function<Object, Object> vanilla) {
		return ephemera$getOrBorrow(groupsByFeature, featureType, vanilla);
	}

	@Unique
	private static Object ephemera$getOrBorrow(Map<Object, Object> map, Object key, Function<Object, Object> vanilla) {
		if (!RenderThreadListPool.featureGroupPoolingAllowed()) {
			return map.computeIfAbsent(key, vanilla);
		}
		Object list = map.get(key);
		if (list == null) {
			list = RenderThreadListPool.borrow();
			map.put(key, list);
		}
		return list;
	}
}
