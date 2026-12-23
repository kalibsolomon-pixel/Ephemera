package com.ephemera.mixin.client.ui;

import com.ephemera.visuals.PerformanceRecorder;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Ctrl+Shift+F8 starts and saves a performance recording. */
@Mixin(KeyboardHandler.class)
abstract class RecorderKeyMixin {
	@Inject(method = "keyPress", at = @At("HEAD"), cancellable = true)
	private void ephemera$toggleRecording(long window, int action, KeyEvent event, CallbackInfo ci) {
		if (action != InputConstants.PRESS || event.key() != InputConstants.KEY_F8 || !event.hasControlDown()
				|| !event.hasShiftDown() || event.hasAltDown()
				|| Minecraft.getInstance().level == null && !PerformanceRecorder.recording()) return;
		PerformanceRecorder.toggle();
		ci.cancel();
	}
}
