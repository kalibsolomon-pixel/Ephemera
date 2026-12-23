package com.ephemera.ui;

import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.resources.Identifier;

/** Material Symbols Rounded, limited to the glyphs in the settings sidebar. */
final class RailIcons {
	static final FontDescription FACE = new FontDescription.Resource(
		Identifier.fromNamespaceAndPath("ephemera", "settings_icons"));
	static final Component SEARCH = icon("\uef7a");
	static final Component FILTER = icon("\ue152");
	private static final Component[] TABS = new Component[SettingsTab.values().length];

	static {
		for (SettingsTab tab : SettingsTab.values()) {
			TABS[tab.ordinal()] = icon(switch (tab) {
				case SETUP -> "\ue152";     // tune setup
				case GENERAL -> "\ue429";     // tune
				case QUALITY -> "\ue3f4";     // image
				case PACING -> "\ue9e4";      // speed
				case RENDERING -> "\ue53b";   // layers
				case CULLING -> "\ue8f5";     // visibility_off
				case VISUALS -> "\ue430";     // wb_sunny
				case INTERFACE -> "\ue871";   // dashboard
				case ENGINE -> "\ue322";      // memory
				case DIAGNOSTICS -> "\uf190"; // monitoring
			});
		}
	}

	private RailIcons() {}

	static Component tab(SettingsTab tab) {
		return TABS[tab.ordinal()];
	}

	private static Component icon(String glyph) {
		return Component.literal(glyph).withStyle(style -> style.withFont(FACE));
	}
}
