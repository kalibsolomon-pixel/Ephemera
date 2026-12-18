package com.ephemera.mixin.client.backend;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import java.util.List;
import net.minecraft.client.renderer.RenderPipelines;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class ItemPipelineWarmupTest {
	@Test
	void reloadCoversEveryItemVariantByIdentityWithoutDuplicates() throws ReflectiveOperationException {
		var required = RenderPipelines.requiredPipelines();
		var optional = RenderPipelines.optionalPipelines();
		var hook = ItemPipelineWarmupMixin.class.getDeclaredMethod("ephemera$includeItemVariants", List.class);
		hook.setAccessible(true);
		@SuppressWarnings("unchecked")
		var warmed = (List<RenderPipeline>) hook.invoke(null, optional);
		assertEquals(optional, warmed.subList(0, optional.size()));
		assertEquals(warmed, hook.invoke(null, warmed));
		for (var variant : List.of(RenderPipelines.ITEM_CUTOUT, RenderPipelines.ITEM_CUTOUT_GLINT,
				RenderPipelines.ITEM_CUTOUT_GLINT_SPECIAL, RenderPipelines.ITEM_TRANSLUCENT,
				RenderPipelines.ITEM_TRANSLUCENT_GLINT, RenderPipelines.ITEM_TRANSLUCENT_GLINT_SPECIAL)) {
			long queued = required.stream().filter(p -> p == variant).count()
				+ warmed.stream().filter(p -> p == variant).count();
			assertEquals(1, queued, variant.getLocation().toString());
		}
	}
}
