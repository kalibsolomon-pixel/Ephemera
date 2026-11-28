package com.ephemera.mixin.client.ui;

import net.minecraft.client.Options;
import net.minecraft.client.PreferredGraphicsApi;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Reads the startup graphics-backend snapshot vanilla captures for its restart-required check, so
 * {@code EphemeraSettingsScreen} can refine the semantics: exclusive fullscreen applies live
 * through Ephemera's window modes on 26.2 (whose vanilla restart check also covers it), and 26.3
 * removed the exclusive-fullscreen startup field entirely — only the backend remains on both.
 */
@Mixin(Options.class)
public interface OptionsStartupAccessor {
	@Accessor("preferredGraphicsBackendFromStartup") PreferredGraphicsApi ephemera$backendFromStartup();
}
