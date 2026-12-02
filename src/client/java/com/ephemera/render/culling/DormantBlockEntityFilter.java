package com.ephemera.render.culling;

import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.BrushableBlockRenderer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BrushableBlockEntity;

/**
 * Fast-path filter for dormant {@link BrushableBlockEntity} blocks (e.g. decorative Suspicious
 * Sand / Gravel on multiplayer desert arenas).
 *
 * <p>Vanilla {@link BrushableBlockRenderer#submit} returns immediately without submitting any
 * geometry whenever {@code hitDirection == null} or the contained item is empty. Skipping those
 * dormant block entities before occlusion map lookups and {@code tryExtractRenderState()} avoids
 * massive per-frame CPU overhead and {@code BrushableBlockRenderState} / {@code ItemStackRenderState}
 * allocations while preserving active archaeology brushing identically.
 */
public final class DormantBlockEntityFilter {
	private static BlockEntityRenderDispatcher cachedDispatcher;
	private static boolean vanillaBrushableRenderer;

	private DormantBlockEntityFilter() {}

	public static void invalidate() {
		cachedDispatcher = null;
		vanillaBrushableRenderer = false;
	}

	public static boolean isDormantVanillaBrushable(
		BlockEntity blockEntity,
		BlockEntityRenderDispatcher dispatcher
	) {
		if (blockEntity == null || blockEntity.getClass() != BrushableBlockEntity.class) {
			return false;
		}
		BrushableBlockEntity brushable = (BrushableBlockEntity) blockEntity;
		if (brushable.getHitDirection() != null && !brushable.getItem().isEmpty()) {
			return false;
		}
		if (dispatcher != cachedDispatcher) {
			BlockEntityRenderer<?, ?> renderer = dispatcher.getRenderer(brushable);
			vanillaBrushableRenderer = renderer != null && renderer.getClass() == BrushableBlockRenderer.class;
			cachedDispatcher = dispatcher;
		}
		return vanillaBrushableRenderer;
	}
}
