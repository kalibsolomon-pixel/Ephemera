package com.ephemera.mixin.client.ui;

import com.ephemera.ui.EphemeraSettingsScreen;
import net.minecraft.client.Options;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.client.gui.screens.options.VideoSettingsScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Mixin(VideoSettingsScreen.class)
abstract class VideoSettingsScreenMixin extends OptionsSubScreen {
	protected VideoSettingsScreenMixin(Screen parent, Options options, Component title) {
		super(parent, options, title);
	}

	@Inject(method = "addOptions", at = @At("TAIL"))
	private void ephemera$addSettings(CallbackInfo ci) {
		if (lastScreen instanceof EphemeraSettingsScreen) return;
		list.addSmall(List.of(Button.builder(Component.translatableWithFallback("ephemera.settings.open", "Ephemera..."),
			button -> minecraft.setScreen(new EphemeraSettingsScreen(this))).build()));
	}
}
