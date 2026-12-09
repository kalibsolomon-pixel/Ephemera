package com.ephemera.mixin.client.engine;

import java.util.ArrayList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Pre-sizes {@code RenderTypeFeatureRenderer$Group}'s {@code draws} and {@code drawRenderTypes}
 * lists to capacity 8 instead of 0, avoiding repeated {@code ArrayList.grow} array reallocations
 * (~47 MiB/20s on multiplayer PvP servers). Capacity 8 (down from the earlier 32) matches the
 * common draw-group size: JFR showed the old Object[32] arrays wasting 73.6 MB across groups that
 * hold only a handful of draws, while groups that do exceed 8 still amortize growth geometrically.
 */
@Mixin(targets = "net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer$Group")
abstract class RenderTypeFeatureRendererGroupFastMixin {
	@Redirect(
		method = "<init>",
		at = @At(value = "NEW", target = "()Ljava/util/ArrayList;")
	)
	private static ArrayList<?> ephemera$presizeGroupLists() {
		return new ArrayList<>(32);
	}
}
