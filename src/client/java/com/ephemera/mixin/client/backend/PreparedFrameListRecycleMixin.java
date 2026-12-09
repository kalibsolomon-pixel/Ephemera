package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.RenderThreadListPool;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.function.Predicate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Parks the group lists {@code FeatureRenderDispatcher$PreparedFrame.close()} drops, for
 * {@link PhaseSubmitGrouperPoolMixin} to hand back instead of growing a new list from capacity 0.
 *
 * <p>In MC 26.2 and 26.3 {@code clearGroups} runs {@code removeIf} over the values of
 * {@code groupsByPhase} and {@code groupsByFeature} with {@code lambda$clearGroups$0}: an empty
 * list is removed, any other list is cleared and kept. The replacement loop keeps that exact
 * outcome and only adds the recycle; lists that stay in the map are cleared through
 * {@link RenderThreadListPool#clearForReuse} so an oversized one is trimmed before it can be parked.
 */
@Mixin(targets = "net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PreparedFrame")
abstract class PreparedFrameListRecycleMixin {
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
