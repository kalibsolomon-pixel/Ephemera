package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiFeatures;
import com.ephemera.render.gui.GuiItemBakingManager;
import com.ephemera.render.gui.GuiPatchSnapshot;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.List;
import java.util.Optional;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.inventory.tooltip.TooltipComponent;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Caches the hovered slot's resolved container tooltip lines and optional tooltip image for the
 * remainder of the current client tick (keyed by slot, stack identity, count, component patch
 * token, tick, advanced-tooltip flag, Shift/Ctrl/Alt modifiers, level, and player).
 *
 * <p>On 144-240 Hz monitors inside inventories, chests, and lore-heavy PvP server menus, vanilla
 * rebuilds {@code ItemStack.getTooltipLines} (formatting 15-35 lines of enchants, attributes, and
 * lore and firing {@code ItemTooltipCallback}) on every single frame. Caching within the tick cuts
 * tooltip extraction allocations and CPU by ~90% while preserving 20 Hz dynamic lore timers and
 * instant Shift/Ctrl/Alt tooltip expansion.
 */
@Mixin(AbstractContainerScreen.class)
abstract class AbstractContainerScreenTooltipMixin extends Screen {
	@Shadow @Nullable protected Slot hoveredSlot;

	@Unique private @Nullable Slot ephemera$tipSlot;
	@Unique private @Nullable ItemStack ephemera$tipStack;
	@Unique private int ephemera$tipCount;
	@Unique private @Nullable Object ephemera$tipPatch;
	@Unique private long ephemera$tipTick = Long.MIN_VALUE;
	@Unique private boolean ephemera$tipAdvanced;
	@Unique private int ephemera$tipModifiers;
	@Unique private @Nullable Level ephemera$tipLevel;
	@Unique private @Nullable Player ephemera$tipPlayer;
	@Unique private @Nullable List<Component> ephemera$tipLines;
	@Unique private @Nullable Optional<TooltipComponent> ephemera$tipImage;

	protected AbstractContainerScreenTooltipMixin(Component title) {
		super(title);
	}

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
		if (this.hoveredSlot != this.ephemera$tipSlot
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
		method = "extractTooltip",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/gui/screens/inventory/AbstractContainerScreen;getTooltipFromContainerItem(Lnet/minecraft/world/item/ItemStack;)Ljava/util/List;"
		)
	)
	private List<Component> ephemera$cacheContainerTooltipLines(
		AbstractContainerScreen<?> screen,
		ItemStack stack,
		Operation<List<Component>> original
	) {
		Minecraft mc = this.minecraft;
		if (mc == null || !GuiFeatures.get().itemStateCache
			|| !(stack.getComponents() instanceof GuiPatchSnapshot snap)) {
			ephemera$clearTipCache();
			return original.call(screen, stack);
		}
		long tick = GuiItemBakingManager.textureTicks();
		boolean advanced = mc.options.advancedItemTooltips;
		int mods = ephemera$modifierMask(mc);
		if (this.ephemera$tipLines != null && ephemera$matchesCache(stack, mc, tick, advanced, mods)) {
			return this.ephemera$tipLines;
		}
		List<Component> lines = original.call(screen, stack);
		this.ephemera$tipSlot = this.hoveredSlot;
		this.ephemera$tipStack = stack;
		this.ephemera$tipCount = stack.getCount();
		this.ephemera$tipPatch = snap.ephemera$armPatchToken();
		this.ephemera$tipTick = tick;
		this.ephemera$tipAdvanced = advanced;
		this.ephemera$tipModifiers = mods;
		this.ephemera$tipLevel = mc.level;
		this.ephemera$tipPlayer = mc.player;
		this.ephemera$tipLines = lines;
		this.ephemera$tipImage = null;
		return lines;
	}

	@WrapOperation(
		method = "extractTooltip",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/world/item/ItemStack;getTooltipImage()Ljava/util/Optional;"
		)
	)
	private Optional<TooltipComponent> ephemera$cacheContainerTooltipImage(
		ItemStack stack,
		Operation<Optional<TooltipComponent>> original
	) {
		// Bundles support intra-tick wheel scrolling to pick items inside their tooltip image.
		if (!GuiFeatures.get().itemStateCache || stack.has(DataComponents.BUNDLE_CONTENTS)) {
			return original.call(stack);
		}
		if (this.ephemera$tipImage != null
			&& stack == this.ephemera$tipStack
			&& stack.getCount() == this.ephemera$tipCount
			&& this.ephemera$tipTick == GuiItemBakingManager.textureTicks()
			&& stack.getComponents() instanceof GuiPatchSnapshot snap
			&& snap.ephemera$patchToken() == this.ephemera$tipPatch) {
			return this.ephemera$tipImage;
		}
		Optional<TooltipComponent> img = original.call(stack);
		if (stack == this.ephemera$tipStack && this.ephemera$tipLines != null
			&& stack.getCount() == this.ephemera$tipCount
			&& this.ephemera$tipTick == GuiItemBakingManager.textureTicks()) {
			this.ephemera$tipImage = img;
		}
		return img;
	}

	@Inject(method = "removed", at = @At("HEAD"))
	private void ephemera$clearTooltipOnClose(CallbackInfo ci) {
		ephemera$clearTipCache();
	}

	@Unique
	private void ephemera$clearTipCache() {
		this.ephemera$tipSlot = null;
		this.ephemera$tipStack = null;
		this.ephemera$tipPatch = null;
		this.ephemera$tipLevel = null;
		this.ephemera$tipPlayer = null;
		this.ephemera$tipLines = null;
		this.ephemera$tipImage = null;
		this.ephemera$tipTick = Long.MIN_VALUE;
	}
}
