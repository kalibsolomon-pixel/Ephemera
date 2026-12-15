package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.CompactNonNullIterable;
import net.minecraft.client.renderer.feature.FeatureRenderer;
import net.minecraft.client.renderer.feature.FeatureRendererMap;
import net.minecraft.client.renderer.feature.FeatureRendererType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces {@link FeatureRendererMap#values()}'s per-call Guava {@code Iterables.filter} +
 * {@code Arrays.asList} + {@code Iterators$5} wrapper chain (invoked twice per
 * {@code FeatureRenderDispatcher.prepareFrameWithContext}) with a compact non-null snapshot rebuilt
 * only when {@link FeatureRendererMap#put} mutates the table.
 */
@Mixin(FeatureRendererMap.class)
abstract class FeatureRendererMapFastMixin {
	@Shadow private FeatureRenderer<?>[] renderers;

	@Unique private final CompactNonNullIterable<FeatureRenderer<?>> ephemera$values = new CompactNonNullIterable<>();
	@Unique private boolean ephemera$valuesDirty = true;

	@Inject(method = "put", at = @At("TAIL"))
	private void ephemera$markValuesDirty(FeatureRendererType<?> type, FeatureRenderer<?> renderer, CallbackInfo ci) {
		this.ephemera$valuesDirty = true;
	}

	/**
	 * @author Ephemera
	 * @reason Eliminates per-frame {@code Arrays$ArrayList}, {@code Iterables$4}, and Guava
	 *         {@code Iterators$5} allocations on every {@code FeatureRenderDispatcher} frame pass.
	 */
	@Overwrite
	public Iterable<FeatureRenderer<?>> values() {
		if (this.ephemera$valuesDirty) {
			this.ephemera$values.rebuild(this.renderers);
			this.ephemera$valuesDirty = false;
		}
		return this.ephemera$values;
	}
}
