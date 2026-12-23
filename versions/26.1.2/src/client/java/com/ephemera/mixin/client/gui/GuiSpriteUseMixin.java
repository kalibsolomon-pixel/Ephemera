package com.ephemera.mixin.client.gui;

import com.ephemera.render.terrain.VisibleSpriteTracker;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Block textures on the screen, like the one inside a Nether portal. */
@Mixin(GuiGraphicsExtractor.class)
abstract class GuiSpriteUseMixin {
	@Inject(method = "blitSprite(Lcom/mojang/blaze3d/pipeline/RenderPipeline;Lnet/minecraft/client/renderer/texture/TextureAtlasSprite;IIIII)V", at = @At("HEAD"))
	private void ephemera$noteSprite(RenderPipeline pipeline, TextureAtlasSprite sprite, int x, int y, int width, int height, int color, CallbackInfo ci) {
		VisibleSpriteTracker.drawn(sprite);
	}
}
