package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.RenderThreadListPool;
import com.ephemera.render.backend.SingletonObjectCollection;
import it.unimi.dsi.fastutil.ints.Int2ObjectAVLTreeMap;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.function.Consumer;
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
 * <p>In MC 26.2 and 26.3 {@code clearGroups} runs {@code removeIf} over the values of
 * {@code groupsByPhase} and {@code groupsByFeature} with {@code lambda$clearGroups$0}: an empty
 * list is removed, any other list is cleared and kept. The replacement loop keeps that exact
 * outcome and only adds the recycle; lists that stay in the map are cleared through
 * {@link RenderThreadListPool#clearForReuse} so an oversized one is trimmed before it can be parked.
 */
@Mixin(targets = "net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PreparedFrame")
abstract class PreparedFrameListRecycleMixin {
	@Unique private static boolean ephemera$sawEmptyList;
	@Unique private static final Consumer<List<?>> EPHEMERA$CHECK_EMPTY = list -> {
		if (list.isEmpty()) {
			ephemera$sawEmptyList = true;
		}
	};
	@Unique private static final Consumer<List<?>> EPHEMERA$CLEAR_ALL = RenderThreadListPool::clearForReuse;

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
		method = "clearGroups",
		at = @At(value = "INVOKE", target = "Ljava/util/Collection;removeIf(Ljava/util/function/Predicate;)Z"),
		require = 1
	)
	@SuppressWarnings({"rawtypes", "unchecked"})
	private static boolean ephemera$recycleDroppedGroupLists(Collection lists, Predicate vanilla) {
		if (!RenderThreadListPool.featureGroupPoolingAllowed()) {
			return lists.removeIf(vanilla);
		}
		if (lists.isEmpty()) {
			return false;
		}
		// IdentityHashMap$Values.forEach walks the backing array with zero ValueIterator allocation.
		// On steady frames where no group list is empty, clear all lists without allocating an iterator.
		ephemera$sawEmptyList = false;
		lists.forEach(EPHEMERA$CHECK_EMPTY);
		if (!ephemera$sawEmptyList) {
			lists.forEach(EPHEMERA$CLEAR_ALL);
			return false;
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
