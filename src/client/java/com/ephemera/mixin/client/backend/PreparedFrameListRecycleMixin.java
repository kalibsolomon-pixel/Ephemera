package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.RenderThreadListPool;
import com.ephemera.render.backend.SingletonObjectCollection;
import it.unimi.dsi.fastutil.ints.Int2ObjectAVLTreeMap;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Parks the group lists {@code FeatureRenderDispatcher$PreparedFrame.close()} drops, for
 * {@link PhaseSubmitGrouperPoolMixin} to hand back instead of growing a new list from capacity 0,
 * and avoids per-pass {@code Int2ObjectAVLTreeMap$ValueIterator} allocations when iterating empty
 * or single-order {@code submitsPerOrder} maps in {@code executeOpaque} /
 * {@code executeTranslucent} / {@code executeTranslucentAfterTerrain}.
 *
 * <p>In MC 26.2+ {@code close()} calls {@code clearGroups(map.values())} on {@code IdentityHashMap}
 * fields {@code groupsByPhase} and {@code groupsByFeature}. Because {@code IdentityHashMap$Values}
 * inherits {@code Iterable.forEach} (allocating {@code ValueIterator}), steady non-empty frames use
 * {@link IdentityHashMap#forEach(BiConsumer)} directly on the owning map (zero-allocation array
 * walk) and return {@link Collections#emptyList()} to {@code clearGroups}. Whenever any list is
 * empty, we hand the real {@code map.values()} to {@code clearGroups} for single-pass removal and
 * recycling through {@link RenderThreadListPool}.
 */
@Mixin(targets = "net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PreparedFrame")
abstract class PreparedFrameListRecycleMixin {
	@Unique private boolean ephemera$sawEmptyList;
	@Unique private boolean ephemera$inForEach;
	@Unique private BiConsumer<Object, List<?>> ephemera$checkEmpty;

	@Redirect(
		method = {"executeOpaque", "executeTranslucent", "executeTranslucentAfterTerrain"},
		at = @At(value = "INVOKE", target = "Lit/unimi/dsi/fastutil/ints/Int2ObjectAVLTreeMap;values()Lit/unimi/dsi/fastutil/objects/ObjectCollection;"),
		require = 3
	)
	@SuppressWarnings({"rawtypes", "unchecked"})
	private static ObjectCollection ephemera$fastOrderValues(Int2ObjectAVLTreeMap map) {
		return SingletonObjectCollection.values(map);
	}

	@Redirect(
		method = "close",
		at = @At(value = "INVOKE", target = "Ljava/util/Map;values()Ljava/util/Collection;"),
		require = 2
	)
	@SuppressWarnings({"rawtypes", "unchecked"})
	private Collection ephemera$fastClearSteadyIdentityMap(Map map) {
		if (!RenderThreadListPool.featureGroupPoolingAllowed() || map.isEmpty()) {
			return map.isEmpty() ? Collections.emptyList() : map.values();
		}
		if (map instanceof IdentityHashMap && !this.ephemera$inForEach) {
			BiConsumer<Object, List<?>> checkEmpty = this.ephemera$checkEmpty;
			if (checkEmpty == null) {
				checkEmpty = (k, list) -> {
					if (list.isEmpty()) {
						this.ephemera$sawEmptyList = true;
					}
				};
				this.ephemera$checkEmpty = checkEmpty;
			}
			this.ephemera$inForEach = true;
			try {
				this.ephemera$sawEmptyList = false;
				map.forEach(checkEmpty);
				if (!this.ephemera$sawEmptyList) {
					map.forEach(RenderThreadListPool.CLEAR_FOR_REUSE_ENTRY);
					return Collections.emptyList();
				}
			} finally {
				this.ephemera$inForEach = false;
			}
		}
		return map.values();
	}

	@Redirect(
		method = "clearGroups",
		at = @At(value = "INVOKE", target = "Ljava/util/Collection;removeIf(Ljava/util/function/Predicate;)Z"),
		require = 1
	)
	@SuppressWarnings({"rawtypes", "unchecked"})
	private static boolean ephemera$recycleDroppedGroupLists(Collection lists, Predicate vanilla) {
		if (lists.isEmpty()) {
			return false;
		}
		if (!RenderThreadListPool.featureGroupPoolingAllowed()) {
			return lists.removeIf(vanilla);
		}
		boolean removed = false;
		for (Iterator<List<?>> it = lists.iterator(); it.hasNext();) {
			List<?> list = it.next();
			if (list.isEmpty()) {
				it.remove();
				RenderThreadListPool.recycle(list);
				removed = true;
			} else {
				RenderThreadListPool.clearForReuse(list);
			}
		}
		return removed;
	}
}
