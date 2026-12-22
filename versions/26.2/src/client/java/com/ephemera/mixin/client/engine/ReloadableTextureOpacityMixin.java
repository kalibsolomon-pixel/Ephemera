package com.ephemera.mixin.client.engine;

import com.ephemera.render.instancing.TextureOpacity;
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.ReloadableTexture;
import net.minecraft.client.renderer.texture.SimpleTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Resource pack textures. The image closes after the upload, so it is scanned while it is open. */
@Mixin(ReloadableTexture.class)
abstract class ReloadableTextureOpacityMixin implements TextureOpacity {
	@Unique private int ephemera$opacity = UNKNOWN;

	@Inject(method = "doLoad", at = @At("HEAD"))
	private void ephemera$scanOpacity(NativeImage image, CallbackInfo ci) {
		this.ephemera$opacity = (Object) this.getClass() == SimpleTexture.class ? TextureOpacity.scan(image) : TRANSLUCENT;
	}

	@Override
	public boolean ephemera$opaqueOrClear() {
		return this.ephemera$opacity == OPAQUE_OR_CLEAR;
	}
}
