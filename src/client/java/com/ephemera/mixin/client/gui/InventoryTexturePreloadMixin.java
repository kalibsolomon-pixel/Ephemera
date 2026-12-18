package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiFeatures;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(TitleScreen.class)
abstract class InventoryTexturePreloadMixin {
	// Include the inventory and its player preview in the initial resource reload.
	// This keeps PNG decoding and any glint tinting off the first inventory frame.
	@Inject(method = "registerTextures", at = @At("TAIL"))
	private static void ephemera$registerInventoryTextures(TextureManager textures, CallbackInfo ci) {
		if (!GuiFeatures.get().layerIndexing) return;
		textures.registerForNextReload(AbstractContainerScreen.INVENTORY_LOCATION);
		textures.registerForNextReload(Identifier.withDefaultNamespace("textures/misc/enchanted_glint_armor.png"));
		textures.registerForNextReload(Identifier.withDefaultNamespace("textures/misc/enchanted_glint_item.png"));
	}
}
