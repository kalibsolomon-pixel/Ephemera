package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.ReusableSubListView;
import java.util.List;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Replaces {@code List.subList} inside {@code FeatureRenderDispatcher$PreparedGroup.sliceUnchecked}
 * with {@link ReusableSubListView#view}, eliminating per-group {@code ArrayList$SubList} churn
 * (~2.1 MB / 6 s in {@code terrain_vista_rd16} and every world scene).
 */
@Mixin(targets = "net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PreparedGroup")
abstract class PreparedGroupSliceMixin {
	@Redirect(
		method = "sliceUnchecked",
		at = @At(value = "INVOKE", target = "Ljava/util/List;subList(II)Ljava/util/List;")
	)
	private <E> List<E> ephemera$reusableSlice(List<E> list, int fromIndex, int toIndex) {
		return ReusableSubListView.view(list, fromIndex, toIndex);
	}
}
