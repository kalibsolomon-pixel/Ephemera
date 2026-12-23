package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.VisibleSpriteTracker;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.MeshData;
import java.util.Map;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Items, moving blocks, flames and all else that is not part of a chunk section. */
@Mixin(RenderType.class)
abstract class SpriteDrawMixin {
	@ModifyExpressionValue(method = "draw", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/rendertype/RenderSetup;getTextures()Ljava/util/Map;"))
	private Map<String, RenderSetup.TextureAndSampler> ephemera$noteSprites(Map<String, RenderSetup.TextureAndSampler> textures,
			@Local(argsOnly = true) MeshData mesh) {
		RenderSetup.TextureAndSampler first = textures.get("Sampler0");
		if (first != null) VisibleSpriteTracker.drawn(first.textureView().texture(), mesh);
		return textures;
	}
}
