package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.engine.ReusableListIterators;
import com.ephemera.render.fastwrite.FastCuboidWriter;
import com.ephemera.render.fastwrite.ReusableSpriteExpander;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.Iterator;
import java.util.List;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.UvMapping;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Reuses a single {@link ReusableSpriteExpander} inside 26.3
 * {@link ModelFeatureRenderer#prepareModel} for standard {@link TextureAtlasSprite} UV mappings
 * (eliminating ~19 MB / 8 s of per-model {@code SpriteCoordinateExpander} allocations across
 * chests, beds, banners, and trim layers) and pools the {@code submits} iterator in
 * {@link ModelFeatureRenderer#buildGroup}.
 */
@Mixin(ModelFeatureRenderer.class)
abstract class ModelFeatureRendererSpriteExpanderMixin {
	@Unique
	private final ReusableSpriteExpander ephemera$spriteExpander = new ReusableSpriteExpander();

	@Redirect(
		method = "prepareModel",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/texture/UvMapping;wrap(Lcom/mojang/blaze3d/vertex/VertexConsumer;)Lcom/mojang/blaze3d/vertex/VertexConsumer;"
		)
	)
	private VertexConsumer ephemera$reuseSpriteExpander(UvMapping mapping, VertexConsumer consumer) {
		if (mapping.getClass() == TextureAtlasSprite.class && FastCuboidWriter.isOnRenderThread()) {
			return this.ephemera$spriteExpander.bind(consumer, (TextureAtlasSprite) mapping);
		}
		return mapping.wrap(consumer);
	}

	@Redirect(
		method = "buildGroup",
		at = @At(value = "INVOKE", target = "Ljava/util/List;iterator()Ljava/util/Iterator;")
	)
	@SuppressWarnings({"rawtypes", "unchecked"})
	private static Iterator ephemera$reuseSubmitsIterator(List submits) {
		return ReusableListIterators.acquire(submits);
	}

	@Inject(method = "buildGroup", at = @At("RETURN"))
	private void ephemera$clearSpriteExpander(CallbackInfo ci) {
		this.ephemera$spriteExpander.clear();
	}
}
