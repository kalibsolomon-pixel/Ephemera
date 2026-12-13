package com.ephemera.mixin.client.gui;

import com.ephemera.mixin.client.item.LayerRenderStateSharedQuadsMixin;
import com.ephemera.render.fastwrite.CachedItemQuadList;
import com.ephemera.render.item.LayerSharedQuadsAccess;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertSame;

class SharedItemLayerTest {
	// In game both mixins are on the same layer. Forward reads to the real shared
	// storage here so the GUI test also exercises the zero-copy lookup.
	private static final class Layer extends LayerRenderStateAccessor implements LayerSharedQuadsAccess {
		final LayerRenderStateSharedQuadsMixin storage = new LayerRenderStateSharedQuadsMixin() {};

		@Override public void ephemera$setSharedQuads(CachedItemQuadList quads) {
			storage.ephemera$setSharedQuads(quads);
		}

		@Override public List<BakedQuad> ephemera$renderQuads() {
			return storage.ephemera$renderQuads();
		}
	}

	@Test
	void glintClassificationSeesTheSameQuadsAsItemSubmission() {
		var layer = new Layer();
		var shared = CachedItemQuadList.of(List.of(), false);
		layer.ephemera$setSharedQuads(shared);
		assertSame(shared, layer.ephemera$guiQuads());
		assertSame(shared, layer.ephemera$renderQuads());
	}
}
