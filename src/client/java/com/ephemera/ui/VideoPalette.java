package com.ephemera.ui;

import com.ephemera.EphemeraClient;
import net.fabricmc.loader.api.FabricLoader;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.HashMap;
import java.util.Map;

/** One immutable snapshot for all settings painters. The in-world HUD has its own fixed colors. */
final class VideoPalette {
	static final VideoPalette DEFAULT = new VideoPalette(Map.of());
	static VideoPalette colors = DEFAULT;

	final int window, panel, raised, hover, sunken, border, text, secondary, muted;
	final int marker, ink, action, actionHover, onAction, selection, selectionBorder, track, thumb;
	final int card, divider, fieldBorder, backdrop, scroll, tick;

	VideoPalette(Map<String, Integer> roles) {
		panel = roles.getOrDefault("MATERIAL_PANEL", 0xff202733);
		window = roles.getOrDefault("WINDOW_FILL", alpha(panel, 0xe0));
		raised = roles.getOrDefault("MATERIAL_RAISED", 0xff2e3644);
		hover = roles.getOrDefault("MATERIAL_HOVER", 0xff3a4455);
		sunken = roles.getOrDefault("MATERIAL_SUNKEN", 0xff151c26);
		border = roles.getOrDefault("MATERIAL_BORDER_STRONG", 0xff465162);
		text = roles.getOrDefault("MATERIAL_TEXT", 0xffedf1fb);
		secondary = roles.getOrDefault("MATERIAL_TEXT_SECONDARY", 0xffbec5d6);
		muted = roles.getOrDefault("MATERIAL_TEXT_MUTED", 0xff99a5bb);
		marker = roles.getOrDefault("ACCENT_MARKER", 0xffffe9a6);
		action = roles.getOrDefault("ACTION_STRONG", marker);
		actionHover = roles.getOrDefault("ACTION_HOVER", 0xfffff2c9);
		onAction = roles.getOrDefault("ON_ACTION", 0xff20232b);
		ink = roles.getOrDefault("inspectorInk", marker);
		selection = roles.getOrDefault("inspectorSelection", alpha(marker, 0x24));
		selectionBorder = roles.getOrDefault("inspectorSelectionBorder", alpha(ink, 0x36));
		track = roles.getOrDefault("inspectorTrack", 0xff838d9f);
		thumb = roles.getOrDefault("inspectorThumb", onAction);
		card = alpha(text, 0x10);
		divider = alpha(text, 0x18);
		fieldBorder = alpha(text, 0x38);
		backdrop = alpha(roles.getOrDefault("MATERIAL_CANVAS", 0xff0d121b), 0x44);
		scroll = alpha(text, 0x70);
		tick = UiTheme.lerpColor(track, panel, .55);
	}

	private static int alpha(int rgb, int alpha) {
		return (rgb & 0xffffff) | alpha << 24;
	}

	/** Bound only when Aurora is installed. A profile switch replaces the resolved theme object. */
	private static final class Aurora {
		private final MethodHandle current;
		private final MethodHandle color;
		private final Class<?> token, surface;
		private Object previous;

		private Aurora() throws ReflectiveOperationException {
			Class<?> manager = Class.forName("com.aurora.client.theme.ThemeManager");
			token = Class.forName("com.aurora.client.theme.ThemeToken");
			surface = Class.forName("com.aurora.client.ui.component.MaterialSurface");
			var lookup = MethodHandles.publicLookup();
			current = lookup.unreflect(manager.getMethod("current")).asType(MethodType.methodType(Object.class));
			color = lookup.unreflect(manager.getMethod("color", token));
		}

		static Aurora connect() {
			if (!FabricLoader.getInstance().isModLoaded("aurora")) return null;
			try {
				return new Aurora();
			} catch (ReflectiveOperationException | LinkageError e) {
				EphemeraClient.LOGGER.debug("Aurora theme API unavailable", e);
				return null;
			}
		}

		VideoPalette read() throws Throwable {
			Object theme = current.invokeExact();
			if (theme == previous) return colors;
			Map<String, Integer> roles = new HashMap<>();
			for (Object key : token.getEnumConstants()) {
				roles.put(((Enum<?>) key).name(), (int) color.invoke(key));
			}
			for (String name : new String[]{"inspectorInk", "inspectorSelection", "inspectorSelectionBorder",
					"inspectorTrack", "inspectorThumb"}) {
				try {
					roles.put(name, (int) surface.getMethod(name).invoke(null));
				} catch (NoSuchMethodException ignored) {
					// Older Aurora versions expose the base palette only.
				}
			}
			previous = theme;
			return new VideoPalette(roles);
		}
	}

	private static final class Bridge {
		static Aurora aurora = Aurora.connect();
	}

	static boolean refresh() {
		if (Bridge.aurora == null) return false;
		VideoPalette before = colors;
		try {
			colors = Bridge.aurora.read();
		} catch (Throwable failure) {
			if (failure instanceof VirtualMachineError fatal) throw fatal;
			EphemeraClient.LOGGER.debug("Falling back to the standalone settings theme", failure);
			Bridge.aurora = null;
			colors = DEFAULT;
		}
		return colors != before;
	}
}
