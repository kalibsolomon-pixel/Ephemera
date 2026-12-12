package com.ephemera.mixin.client.engine;

import com.ephemera.render.engine.ReusableListIterators;
import java.util.Iterator;
import java.util.List;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * 26.3 {@link RenderTypeFeatureRenderer#prepareGroup} runs a nested {@code for-each} over
 * {@code this.groups} and each group's {@code draws} to call {@code requestIndexCount}. Pooling
 * both iterators via {@link ReusableListIterators} removes the quadratic {@code ArrayList$Itr}
 * churn across multi-group frames.
 */
@Mixin(RenderTypeFeatureRenderer.class)
abstract class RenderTypeFeatureRendererPrepareIterMixin {
	@Redirect(
		method = "prepareGroup",
		at = @At(value = "INVOKE", target = "Ljava/util/List;iterator()Ljava/util/Iterator;")
	)
	@SuppressWarnings({"rawtypes", "unchecked"})
	private static Iterator ephemera$reusePrepareIterators(List list) {
		return ReusableListIterators.acquire(list);
	}
}
