package com.ephemera.mixin.client.fastwrite;

import com.ephemera.render.fastwrite.VertexRun;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.SpriteCoordinateExpander;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(SpriteCoordinateExpander.class)
public interface VertexRunSpriteMixin extends VertexRun.OnSprite {
	@Accessor("delegate")
	VertexConsumer ephemera$delegate();

	@Accessor("sprite")
	TextureAtlasSprite ephemera$sprite();
}
