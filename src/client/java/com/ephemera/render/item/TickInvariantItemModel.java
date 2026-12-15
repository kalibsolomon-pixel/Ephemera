package com.ephemera.render.item;

/**
 * Implemented by {@code CuboidItemModelWrapper} via mixin to mark item models whose resolved
 * {@code TrackingItemStackRenderState} depends solely on the stack's own components and reload-static
 * model data (never on world time, entity animation, or scoreboard team), allowing
 * {@code GuiItemStateCache} to reuse their GUI render states across client ticks without 20 Hz
 * cache-flush spikes.
 */
public interface TickInvariantItemModel {
	boolean ephemera$isTickInvariant();
}
