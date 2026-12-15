package com.ephemera.mixin.client.ui;

import com.ephemera.ui.DiagnosticsHud;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
import net.minecraft.world.entity.EquipmentSlot;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Draws the optional diagnostics overlay on top of the in-game HUD and avoids per-frame enum array cloning. */
@Mixin(Hud.class)
public abstract class HudDiagnosticsMixin {
	@Unique private static final EquipmentSlot[] EPHEMERA$EQUIPMENT_SLOTS = EquipmentSlot.values();

	@Redirect(
		method = "extractCameraOverlays",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/EquipmentSlot;values()[Lnet/minecraft/world/entity/EquipmentSlot;")
	)
	private static EquipmentSlot[] ephemera$cachedEquipmentSlots() {
		return EPHEMERA$EQUIPMENT_SLOTS;
	}

	@Inject(method = "extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/client/DeltaTracker;)V", at = @At("TAIL"))
	private void ephemera$diagnosticsOverlay(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker, CallbackInfo ci) {
		DiagnosticsHud.render(graphics);
	}
}
