package com.ephemera.ui;

import com.ephemera.platform.FullscreenWindow;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.network.chat.Component;

import java.util.List;
import java.util.Locale;

/**
 * One "Fullscreen Mode" control over vanilla's Fullscreen and Exclusive Fullscreen options:
 * Windowed, Borderless (fullscreen without exclusive mode; Ephemera supplies the borderless
 * window on 26.2) and Exclusive.
 */
final class FullscreenModeBinding extends Binding<FullscreenModeBinding.Mode> {
	enum Mode {
		WINDOWED,
		BORDERLESS,
		EXCLUSIVE;

		Component label() {
			return Component.translatable("ephemera.fullscreen." + name().toLowerCase(Locale.ROOT));
		}
	}

	static final List<Mode> MODES = List.of(Mode.values());

	/**
	 * The window mode the settings screen opened with. The modified pill compares against this
	 * instead of the factory default, so players who simply play in Borderless or Exclusive are not
	 * permanently marked modified with a reset hint that would yank them out of fullscreen. Values
	 * and Reset still work against the factory default (Windowed), so a mode actually changed this
	 * session shows its pill and offers to go back to the vanilla default.
	 */
	private static Mode openingMode = Mode.WINDOWED;

	private final Minecraft minecraft;
	private final Options options;

	FullscreenModeBinding(Minecraft minecraft) {
		this.minecraft = minecraft;
		this.options = minecraft.options;
	}

	/** Snapshots the screen's opening window mode; called when the settings screen opens. */
	static void captureOpeningMode(Minecraft minecraft) {
		captureOpeningMode(modeOf(minecraft.options.fullscreen().get(), minecraft.options.exclusiveFullscreen().get()));
	}

	/** Pins the opening mode directly (the unit-test seam). */
	static void captureOpeningMode(Mode mode) {
		openingMode = mode;
	}

	/** Ephemera's window mode for vanilla's fullscreen and exclusive-fullscreen flags. */
	static Mode modeOf(boolean fullscreen, boolean exclusive) {
		if (!fullscreen) {
			return Mode.WINDOWED;
		}
		return exclusive ? Mode.EXCLUSIVE : Mode.BORDERLESS;
	}

	/** Whether {@code mode} differs from the mode captured when the screen opened. */
	static boolean differsFromOpening(Mode mode) {
		return mode != openingMode;
	}

	/** Whether {@code mode} should show the modified pill (non-default AND changed since open). */
	static boolean isModified(Mode mode) {
		return mode != Mode.WINDOWED && differsFromOpening(mode);
	}

	@Override
	String id() {
		return "fullscreenMode";
	}

	@Override
	Component label() {
		return Component.translatable("ephemera.option.fullscreenMode");
	}

	@Override
	Component description() {
		return Component.translatable("ephemera.tooltip.fullscreenMode." + get().name().toLowerCase(Locale.ROOT));
	}

	@Override
	Mode get() {
		return modeOf(options.fullscreen().get(), options.exclusiveFullscreen().get());
	}

	@Override
	Mode valueIn(EphemeraSettingsScreen.UndoState state) {
		return modeOf(state.valueOf(options.fullscreen()), state.valueOf(options.exclusiveFullscreen()));
	}

	@Override
	void set(Mode mode) {
		if (mode == Mode.WINDOWED) {
			options.fullscreen().set(false);
			return;
		}
		boolean wasFullscreen = options.fullscreen().get();
		options.exclusiveFullscreen().set(mode == Mode.EXCLUSIVE);
		options.fullscreen().set(true);
		if (wasFullscreen && (Object) minecraft.getWindow() instanceof FullscreenWindow window) {
			window.ephemera$reapplyFullscreen();
		}
	}

	@Override
	Mode defaultValue() {
		return Mode.WINDOWED;
	}

	@Override
	boolean modified() {
		return isModified(get());
	}

	@Override
	Component format(Mode value) {
		return value.label();
	}

	@Override
	boolean isVanilla() {
		return true;
	}
}
