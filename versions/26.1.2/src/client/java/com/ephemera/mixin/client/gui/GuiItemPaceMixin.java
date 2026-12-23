package com.ephemera.mixin.client.gui;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.gui.RedrawPacer;
import com.ephemera.render.gui.PacedItem;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.gui.render.DynamicAtlasAllocator;
import net.minecraft.client.gui.render.GuiItemAtlas;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The game draws the icon of every enchanted item anew in every frame, each with draws of its own. Here
 * they keep their place in the atlas and take turns, so each moves {@code guiGlintFps} times a second.
 */
@Mixin(GuiItemAtlas.class)
abstract class GuiItemPaceMixin {
	@Unique private final RedrawPacer ephemera$pacer = new RedrawPacer();
	@Unique private boolean ephemera$started;

	@WrapOperation(method = "getOrUpdate", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/gui/render/DynamicAtlasAllocator;getOrAllocate(Ljava/lang/Object;Z)Lnet/minecraft/client/gui/render/DynamicAtlasAllocator$Slot;"))
	private DynamicAtlasAllocator.Slot ephemera$takeTurns(DynamicAtlasAllocator<Object> atlas, Object item, boolean moving,
			Operation<DynamicAtlasAllocator.Slot> original) {
		var config = EphemeraCommon.config();
		if (!moving || !config.guiGlintRateLimit) return original.call(atlas, item, moving);
		if (!this.ephemera$started) {
			this.ephemera$started = true;
			this.ephemera$pacer.frame(System.nanoTime(), 1_000_000_000L / Math.clamp(config.guiGlintFps, 1, 1000));
		}
		DynamicAtlasAllocator.Slot slot = original.call(atlas, item, false);
		if (slot == null) return null;
		PacedItem icon = (PacedItem) slot;
		if (slot.state() != DynamicAtlasAllocator.SlotState.READY) {
			icon.ephemera$drawn(this.ephemera$pacer.time());
		} else if (icon.ephemera$drawn() != this.ephemera$pacer.time() && this.ephemera$pacer.due(icon.ephemera$drawn())) {
			icon.ephemera$drawn(this.ephemera$pacer.time());
			icon.ephemera$redraw();
		}
		return slot;
	}

	@Inject(method = "endFrame", at = @At("HEAD"))
	private void ephemera$endFrame(CallbackInfo ci) {
		this.ephemera$started = false;
	}
}
