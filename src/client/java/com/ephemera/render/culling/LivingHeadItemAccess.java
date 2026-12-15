package com.ephemera.render.culling;

import net.minecraft.client.renderer.item.ItemStackRenderState;

/**
 * Bridge on {@code LivingEntityRenderState} to lazily materialize a mutable {@code headItem}
 * when an entity actually wears a non-empty custom head item.
 */
public interface LivingHeadItemAccess {
	ItemStackRenderState ephemera$ensureMutableHeadItem();
}
