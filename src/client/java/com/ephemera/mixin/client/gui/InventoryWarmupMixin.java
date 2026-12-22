package com.ephemera.mixin.client.gui;

import java.lang.invoke.MethodHandles;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.client.gui.screens.inventory.EffectsInInventory;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.gui.screens.recipebook.CraftingRecipeBookComponent;
import net.minecraft.client.gui.screens.recipebook.RecipeBookPage;
import net.minecraft.client.gui.screens.recipebook.RecipeButton;
import net.minecraft.world.item.CreativeModeTabs;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
abstract class InventoryWarmupMixin {
	@Unique private int ephemera$warmupTicks;

	// Let join packets bind permissions and registries first. Never open a screen or change the active menu.
	@Inject(method = "tick", at = @At("TAIL"))
	private void ephemera$warmCreativeTabs(CallbackInfo ci) {
		if (ephemera$warmupTicks <= 0) return;
		Minecraft mc = (Minecraft) (Object) this;
		if (mc.level == null || mc.player == null || mc.getConnection() == null) return;
		ephemera$warmupTicks--;
		if (!mc.player.hasInfiniteMaterials() || mc.gui.screen() instanceof CreativeModeInventoryScreen) return;
		var listener = mc.player.connection;
		var trees = listener.searchTrees();
		if (trees == null) return;
		ephemera$warmupTicks = 0;
		var registry = mc.level.registryAccess();
		boolean operator = mc.player.canUseGameMasterBlocks() && mc.options.operatorItemsTab().get();
		if (CreativeModeTabs.tryRebuildTabContents(listener.enabledFeatures(), operator, registry)) {
			var items = List.copyOf(CreativeModeTabs.searchTab().getDisplayItems());
			trees.updateCreativeTooltips(registry, items);
			trees.updateCreativeTags(items);
		}
	}

	// Recipe tabs create ItemStacks, so wait until the server has bound item components.
	// Class initialization runs once, while the first world is still loading.
	@Inject(method = "setLevel", at = @At("TAIL"))
	private void ephemera$prepareInventory(ClientLevel level, CallbackInfo ci) throws IllegalAccessException {
		com.ephemera.engine.common.SectionHintAccess.Generation.current++;
		ephemera$warmupTicks = level == null ? 0 : 40;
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
