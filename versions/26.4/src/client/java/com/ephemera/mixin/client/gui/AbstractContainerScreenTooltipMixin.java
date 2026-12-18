package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiFeatures;
import com.ephemera.render.gui.GuiItemBakingManager;
import com.ephemera.render.gui.GuiPatchSnapshot;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.inventory.SlotWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/** Reuse a slot's tooltip within one tick while its stack, player and input state match. */
@Mixin(SlotWidget.class)
abstract class AbstractContainerScreenTooltipMixin {
	@Shadow public abstract Slot slot();

	@Unique private @Nullable Slot ephemera$tipSlot;
	@Unique private @Nullable ItemStack ephemera$tipStack;
	@Unique private int ephemera$tipCount;
	@Unique private @Nullable Object ephemera$tipPatch;
	@Unique private long ephemera$tipTick = Long.MIN_VALUE;
	@Unique private boolean ephemera$tipAdvanced;
	@Unique private int ephemera$tipModifiers;
	@Unique private @Nullable Level ephemera$tipLevel;
	@Unique private @Nullable Player ephemera$tipPlayer;
	@Unique private @Nullable Tooltip ephemera$tipLines;

	@Unique
	private int ephemera$modifierMask(Minecraft mc) {
		int mask = 0;
		if (mc.hasShiftDown()) mask |= 1;
		if (mc.hasControlDown()) mask |= 2;
		if (mc.hasAltDown()) mask |= 4;
		return mask;
	}

	@Unique
	private boolean ephemera$matchesCache(ItemStack stack, Minecraft mc, long tick, boolean advanced, int mods) {
		if (this.slot() != this.ephemera$tipSlot
			|| stack != this.ephemera$tipStack
			|| stack.getCount() != this.ephemera$tipCount
			|| tick != this.ephemera$tipTick
			|| advanced != this.ephemera$tipAdvanced
			|| mods != this.ephemera$tipModifiers
			|| mc.level != this.ephemera$tipLevel
			|| mc.player != this.ephemera$tipPlayer) {
			return false;
		}
		return stack.getComponents() instanceof GuiPatchSnapshot snap
			&& snap.ephemera$patchToken() == this.ephemera$tipPatch;
	}

	@WrapOperation(
		method = "updateTooltip",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/gui/components/inventory/SlotWidget$TooltipProvider;forSlot(Lnet/minecraft/world/inventory/Slot;)Lnet/minecraft/client/gui/components/Tooltip;"
		)
	)
	private Tooltip ephemera$cacheContainerTooltipLines(
		SlotWidget.TooltipProvider provider,
		Slot slot,
		Operation<Tooltip> original
	) {
		ItemStack stack = slot.getItem();
		Minecraft mc = Minecraft.getInstance();
		if (stack.isEmpty() || mc == null || !GuiFeatures.get().itemStateCache
			|| !(stack.getComponents() instanceof GuiPatchSnapshot snap)) {
			ephemera$clearTipCache();
			return original.call(provider, slot);
		}
		long tick = GuiItemBakingManager.textureTicks();
		boolean advanced = mc.options.advancedItemTooltips;
		int mods = ephemera$modifierMask(mc);
		if (this.ephemera$tipLines != null && ephemera$matchesCache(stack, mc, tick, advanced, mods)) {
			return this.ephemera$tipLines;
		}
		Tooltip lines = original.call(provider, slot);
		this.ephemera$tipSlot = this.slot();
		this.ephemera$tipStack = stack;
		this.ephemera$tipCount = stack.getCount();
		this.ephemera$tipPatch = snap.ephemera$armPatchToken();
		this.ephemera$tipTick = tick;
		this.ephemera$tipAdvanced = advanced;
		this.ephemera$tipModifiers = mods;
		this.ephemera$tipLevel = mc.level;
		this.ephemera$tipPlayer = mc.player;
		this.ephemera$tipLines = lines;
		return lines;
	}

	@Unique
	private void ephemera$clearTipCache() {
		this.ephemera$tipSlot = null;
		this.ephemera$tipStack = null;
		this.ephemera$tipPatch = null;
		this.ephemera$tipLevel = null;
		this.ephemera$tipPlayer = null;
		this.ephemera$tipLines = null;
		this.ephemera$tipTick = Long.MIN_VALUE;
	}
}
