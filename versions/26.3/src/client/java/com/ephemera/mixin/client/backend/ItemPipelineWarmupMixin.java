package com.ephemera.mixin.client.backend;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.renderer.RenderPipelines;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * In 26.3 several item variants share a location. Registration by location drops
 * earlier variants, but the draw cache looks them up by identity. Compile the
 * missing variants with the optional shaders so a first draw never has to join
 * the compiler, while keeping vanilla's fallback for incompatible resource packs.
 */
@Mixin(RenderPipelines.class)
abstract class ItemPipelineWarmupMixin {
	@ModifyReturnValue(method = "optionalPipelines", at = @At("RETURN"))
	private static List<RenderPipeline> ephemera$includeItemVariants(List<RenderPipeline> optional) {
		var required = RenderPipelines.requiredPipelines();
		var result = new ArrayList<>(optional);
		for (var variant : List.of(RenderPipelines.ITEM_CUTOUT, RenderPipelines.ITEM_CUTOUT_GLINT,
				RenderPipelines.ITEM_TRANSLUCENT_GLINT)) {
			if (required.stream().noneMatch(p -> p == variant) && result.stream().noneMatch(p -> p == variant)) {
				result.add(variant);
			}
		}
		return List.copyOf(result);
	}
}
