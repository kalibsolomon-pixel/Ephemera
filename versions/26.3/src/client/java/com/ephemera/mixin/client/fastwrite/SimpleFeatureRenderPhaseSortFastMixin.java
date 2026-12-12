package com.ephemera.mixin.client.fastwrite;

import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import net.minecraft.client.renderer.feature.phase.SimpleFeatureRenderPhase;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Avoids allocating a {@code HashMap$ValueIterator} inside
 * {@link SimpleFeatureRenderPhase#sortFeatureInto} when a feature type has no batched submits.
 */
@Mixin(SimpleFeatureRenderPhase.class)
abstract class SimpleFeatureRenderPhaseSortFastMixin {
	@Redirect(
		method = "sortFeatureInto",
		at = @At(value = "INVOKE", target = "Ljava/util/Collection;iterator()Ljava/util/Iterator;")
	)
	@SuppressWarnings({"rawtypes", "unchecked"})
	private static Iterator ephemera$skipEmptyBatchIterator(Collection batches) {
		return batches.isEmpty() ? Collections.emptyIterator() : batches.iterator();
	}
}
