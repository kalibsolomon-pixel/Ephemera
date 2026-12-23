package com.ephemera.mixin.client.ui;

import com.ephemera.EphemeraCommon;
import com.ephemera.visuals.PerformanceRecorder;
import com.ephemera.visuals.VisualsDiagnostics;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Ctrl+Shift+F8 pins long frames while the stutter recorder is on. Otherwise it starts and saves a performance recording. */
@Mixin(KeyboardHandler.class)
abstract class StutterCaptureMixin {
	@Inject(method = "keyPress", at = @At("HEAD"), cancellable = true)
	private void ephemera$capture(long window, int action, KeyEvent event, CallbackInfo ci) {
		if (action != InputConstants.PRESS || event.key() != InputConstants.KEY_F8
				|| !event.hasControlDown() || !event.hasShiftDown() || event.hasAltDown()) return;
		Minecraft mc = Minecraft.getInstance();
		if (PerformanceRecorder.recording() || mc.level != null && !EphemeraCommon.config().stutterRecorder) {
			PerformanceRecorder.toggle();
			ci.cancel();
			return;
		}
		if (mc.level != null && mc.isWindowActive() && mc.gui.screen() == null && mc.gui.overlay() == null
				&& !mc.isPaused() && VisualsDiagnostics.pinCapture()) {
			mc.gui.hud.setOverlayMessage(Component.translatable("ephemera.recorder.pinned"), false);
		}
	}
}
