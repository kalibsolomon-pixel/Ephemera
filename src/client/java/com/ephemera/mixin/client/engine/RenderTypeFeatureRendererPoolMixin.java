package com.ephemera.mixin.client.engine;

import com.ephemera.render.engine.RenderTypeGroupResettable;
import java.util.List;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Recycles up to 8 {@link RenderTypeFeatureRenderer.Group} instances (and their pre-sized draw
 * lists) per feature renderer across frames, eliminating ~25 MB / 8 s of per-frame
 * {@code Group} + {@code ArrayList} allocations in both MC 26.2 and MC 26.3.
 */
@Mixin(RenderTypeFeatureRenderer.class)
abstract class RenderTypeFeatureRendererPoolMixin {
	@Unique private static final int EPHEMERA$MAX_POOLED_GROUPS = 8;

	@Unique private final RenderTypeFeatureRenderer.Group[] ephemera$groupPool =
		new RenderTypeFeatureRenderer.Group[EPHEMERA$MAX_POOLED_GROUPS];
	@Unique private int ephemera$groupPoolSize;

	@Redirect(
		method = "prepareGroup",
		at = @At(
			value = "NEW",
			target = "(Lnet/minecraft/client/renderer/StagedVertexBuffer;Z)Lnet/minecraft/client/renderer/feature/RenderTypeFeatureRenderer$Group;"
		)
	)
	private RenderTypeFeatureRenderer.Group ephemera$acquireGroup(StagedVertexBuffer stagedBuffer, boolean canReorder) {
		int size = this.ephemera$groupPoolSize;
		if (size > 0) {
			RenderTypeFeatureRenderer.Group reused = this.ephemera$groupPool[--size];
			this.ephemera$groupPool[size] = null;
			this.ephemera$groupPoolSize = size;
			((RenderTypeGroupResettable) (Object) reused).ephemera$reset(stagedBuffer, canReorder);
			return reused;
		}
		return new RenderTypeFeatureRenderer.Group(stagedBuffer, canReorder);
	}

	@Redirect(
		method = "finishExecute",
		at = @At(value = "INVOKE", target = "Ljava/util/List;clear()V")
	)
	@SuppressWarnings("unchecked")
	private void ephemera$recycleGroupsOnFinish(List<RenderTypeFeatureRenderer.Group> groups) {
		int count = groups.size();
		int poolSize = this.ephemera$groupPoolSize;
		for (int i = 0; i < count; i++) {
			RenderTypeFeatureRenderer.Group group = groups.get(i);
			if (poolSize < EPHEMERA$MAX_POOLED_GROUPS
					&& ((Object) group instanceof RenderTypeGroupResettable resettable)
					&& resettable.ephemera$tryRelease()) {
				this.ephemera$groupPool[poolSize++] = group;
			}
		}
		this.ephemera$groupPoolSize = poolSize;
		groups.clear();
	}
}
