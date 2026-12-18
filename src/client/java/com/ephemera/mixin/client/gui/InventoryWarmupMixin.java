package com.ephemera.mixin.client.gui;

import java.lang.invoke.MethodHandles;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.client.gui.screens.inventory.EffectsInInventory;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.gui.screens.recipebook.CraftingRecipeBookComponent;
import net.minecraft.client.gui.screens.recipebook.RecipeBookPage;
import net.minecraft.client.gui.screens.recipebook.RecipeButton;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class InventoryWarmupMixin {
	// Recipe tabs create ItemStacks, so wait until the server has bound item components.
	// Class initialization runs once, while the first world is still loading.
	@Inject(method = "setLevel", at = @At("TAIL"))
	private void ephemera$prepareInventory(ClientLevel level, CallbackInfo ci) throws IllegalAccessException {
		if (level == null) return;
		var lookup = MethodHandles.lookup();
		lookup.accessClass(CreativeModeInventoryScreen.class);
		lookup.ensureInitialized(InventoryScreen.class);
		lookup.ensureInitialized(CraftingRecipeBookComponent.class);
		lookup.ensureInitialized(RecipeBookPage.class);
		lookup.ensureInitialized(RecipeButton.class);
		lookup.ensureInitialized(EffectsInInventory.class);
	}
}
