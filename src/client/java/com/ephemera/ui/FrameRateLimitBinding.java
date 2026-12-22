package com.ephemera.ui;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.pacing.FrameRateLimitPolicy;
import net.minecraft.client.Options;
import net.minecraft.network.chat.Component;

/**
 * Drag for common limits, then use arrow keys to fine-tune the cap by one FPS.
 */
final class FrameRateLimitBinding extends Binding<Integer> {
	private static final SettingRow.SliderModel<Integer> SLIDER_MODEL = new SettingRow.SliderModel<>() {
		@Override
		public double toFraction(Integer value) {
			return FrameRateLimitPolicy.toSliderFraction(value == null ? FrameRateLimitPolicy.UNLIMITED : value);
		}

		@Override
		public Integer fromFraction(double fraction) {
			return FrameRateLimitPolicy.fromSliderFraction(fraction);
		}

		@Override
		public int stops() {
			return 0;
		}

		@Override
		public boolean fineControls() {
			return true;
		}

		@Override
		public Integer step(Integer value, int dir) {
			return FrameRateLimitPolicy.fineStep(value == null ? FrameRateLimitPolicy.UNLIMITED : value, dir);
		}
	};

	private final Options options;

	private FrameRateLimitBinding(Options options) {
		this.options = options;
	}

	static SettingRow.Slider<Integer> row(Options options) {
		return new SettingRow.Slider<>(new FrameRateLimitBinding(options), SLIDER_MODEL, false);
	}

	static boolean canMatch(int hz) {
		return hz >= FrameRateLimitPolicy.MIN_FPS && hz <= FrameRateLimitPolicy.MAX_FINITE_FPS;
	}

	/** One edit, just like nudging the slider. Moving between displays never changes the saved cap. */
	static boolean matchDisplay(SettingRow row, SettingRow.Host host) {
		if (!(row instanceof SettingRow.Slider<?> slider) || !slider.enabled()
				|| !(slider.binding instanceof FrameRateLimitBinding cap)) return false;
		int hz = host.displayHz();
		if (!canMatch(hz) || cap.get() == hz) return false;
		cap.set(hz);
		host.changed(cap);
		return true;
	}

	@Override
	String id() {
		return "extendedFpsLimit";
	}

	@Override
	Component label() {
		return Component.translatable("options.framerateLimit");
	}

	@Override
	Component description() {
		return Component.translatable("ephemera.tooltip.extendedFpsLimit");
	}

	@Override
	Integer get() {
		return limit(options.framerateLimit().get(), EphemeraCommon.config());
	}

	@Override
	Integer valueIn(EphemeraSettingsScreen.UndoState state) {
		return limit(state.valueOf(options.framerateLimit()), state.cfg());
	}

	/** Vanilla holds the cap up to its own unlimited stop; Ephemera's field takes over above it. */
	private static int limit(int vanilla, EphemeraConfig cfg) {
		return vanilla < FrameRateLimitPolicy.VANILLA_UNLIMITED_CUTOFF ? vanilla
			: FrameRateLimitPolicy.sanitizeExtended(cfg.extendedFpsLimit);
	}

	@Override
	void set(Integer value) {
		int target = value == null ? FrameRateLimitPolicy.UNLIMITED : value;
		EphemeraConfig cfg = EphemeraCommon.config();
		cfg.extendedFpsLimit = FrameRateLimitPolicy.sanitizeExtended(target);
		options.framerateLimit().set(FrameRateLimitPolicy.vanillaSetting(target));
	}

	@Override
	Integer defaultValue() {
		return FrameRateLimitPolicy.DEFAULT_FPS;
	}

	@Override
	Component format(Integer value) {
		if (value == null || value <= FrameRateLimitPolicy.UNLIMITED) {
			return Component.translatable("options.framerateLimit.max");
		}
		return Component.translatable("options.framerate", value);
	}
}
