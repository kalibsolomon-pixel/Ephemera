package com.ephemera.mixin.client.item;

import com.ephemera.render.fastwrite.CachedItemQuadList;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import java.util.List;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.ItemQuads;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Backs MC 26.3 {@link ItemQuads} lists with immutable {@link CachedItemQuadList} instances once
 * at model-bake time so {@code FastQuadWriter.writeItemRun} and {@code writeFoilRun} index raw
 * {@code BakedQuad[]} arrays directly without megamorphic {@code ImmutableCollections$ListN.get}
 * dispatch or per-quad null scans.
 */
@Mixin(ItemQuads.class)
abstract class ItemQuadsCachedListMixin {
	@ModifyReturnValue(method = "split", at = @At("RETURN"))
	private static ItemQuads ephemera$wrapInCachedLists(ItemQuads split) {
		List<BakedQuad> all = split.all();
		if (all.isEmpty()) {
			return split;
		}
		List<BakedQuad> solid = split.solid();
		List<BakedQuad> translucent = split.translucent();
		if (translucent.isEmpty()) {
			CachedItemQuadList cached = CachedItemQuadList.of(all, false);
			return new ItemQuads(cached, cached, List.of());
		}
		if (solid.isEmpty()) {
			CachedItemQuadList cached = CachedItemQuadList.of(all, true);
			return new ItemQuads(cached, List.of(), cached);
		}
		return new ItemQuads(
			CachedItemQuadList.of(all, true),
			CachedItemQuadList.of(solid, false),
			CachedItemQuadList.of(translucent, true)
		);
	}
}
