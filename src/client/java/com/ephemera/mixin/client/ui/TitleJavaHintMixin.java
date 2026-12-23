package com.ephemera.mixin.client.ui;

import com.ephemera.ui.JavaSettingsHint;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The title screen only ticks once startup and any first-run screens are done. */
@Mixin(TitleScreen.class)
abstract class TitleJavaHintMixin {
	@Inject(method = "tick", at = @At("TAIL"))
	private void ephemera$showJavaHint(CallbackInfo ci) {
		JavaSettingsHint.showOnce((Screen) (Object) this);
	}
}
