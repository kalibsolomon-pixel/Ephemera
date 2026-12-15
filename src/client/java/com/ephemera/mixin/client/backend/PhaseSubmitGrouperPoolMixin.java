package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.RenderThreadListPool;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import java.util.function.Function;
import net.minecraft.client.renderer.feature.FeatureRendererType;
import net.minecraft.client.renderer.feature.submit.SubmitNode;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Takes {@code FeatureRenderDispatcher$PhaseSubmitGrouper}'s missing per-phase and per-feature
 * group lists from {@link RenderThreadListPool} instead of {@code new ArrayList()}, and avoids
 * {@code ArrayList$Itr} + {@code ArrayList.toArray -> Arrays.copyOf} churn in
 * {@code acceptFeatureGroup} for {@link RandomAccess} submit lists.
 *
 * <p>In MC 26.2 and 26.3 the constructor and {@code addOrExtendGroup} each call
 * {@code computeIfAbsent} on a {@code PreparedFrame} map with a non-capturing lambda that only
 * returns {@code new ArrayList()}. The replacement does the same get-then-put with a borrowed
 * (always empty) list; lists dropped by {@code PreparedFrame.close()} come back through
 * {@link PreparedFrameListRecycleMixin}.
 */
@Mixin(targets = "net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PhaseSubmitGrouper")
abstract class PhaseSubmitGrouperPoolMixin {
	@Shadow @Final private List<SubmitNode> allSubmits;

	@Shadow
	private void addOrExtendGroup(FeatureRendererType<?> featureType, boolean isTranslucent, int start, int end) {
		throw new AssertionError();
	}

	/**
	 * @author Ephemera
	 * @reason Replaces {@code Collection.iterator()} validation and {@code ArrayList.addAll(Collection)}
	 *         (which calls {@code toArray() -> Arrays.copyOf}) with indexed loops for
	 *         {@link RandomAccess} lists, eliminating per-group array copy allocations.
	 */
	@Overwrite
	public <Submit extends SubmitNode> void acceptFeatureGroup(
		FeatureRendererType<Submit> featureType,
		Collection<Submit> submits,
		boolean isTranslucent
	) {
		if (submits.isEmpty()) {
			return;
		}
		if (submits instanceof List<Submit> list && submits instanceof RandomAccess) {
			int n = list.size();
			for (int i = 0; i < n; i++) {
				Submit submit = list.get(i);
				if (submit.featureType() != featureType) {
					throw new IllegalArgumentException("Submit " + submit + " does not match feature type " + featureType);
				}
			}
			int start = this.allSubmits.size();
			if (this.allSubmits instanceof ArrayList<SubmitNode> al) {
				al.ensureCapacity(start + n);
			}
			for (int i = 0; i < n; i++) {
				this.allSubmits.add(list.get(i));
			}
			int end = this.allSubmits.size() - 1;
			this.addOrExtendGroup(featureType, isTranslucent, start, end);
			return;
		}
		for (Submit submit : submits) {
			if (submit.featureType() != featureType) {
				throw new IllegalArgumentException("Submit " + submit + " does not match feature type " + featureType);
			}
		}
		int start = this.allSubmits.size();
		this.allSubmits.addAll(submits);
		int end = this.allSubmits.size() - 1;
		this.addOrExtendGroup(featureType, isTranslucent, start, end);
	}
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
