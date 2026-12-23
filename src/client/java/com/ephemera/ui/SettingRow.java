package com.ephemera.ui;

import static com.ephemera.ui.VideoPalette.colors;

import com.ephemera.core.diagnostics.FrameBudget;
import com.ephemera.core.diagnostics.FrameHitches;
import com.ephemera.core.diagnostics.MotionTiming;
import com.ephemera.core.diagnostics.FrameMetrics;
import com.ephemera.visuals.VisualsDiagnostics;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * One line on a settings page. Option rows edit a {@link Binding}, so the same switch, slider and
 * choice controls serve both Ephemera config fields and vanilla options.
 */
abstract class SettingRow {
	/** Option row height. Rows sit flush against each other, like Reese's Sodium Options. */
	static final int HEIGHT = 24;
	static final int BOX_H = HEIGHT;

	interface Host {
		Font font();

		default int displayHz() { return 0; }
		default boolean appliesOnClose(Binding<?> binding) { return false; }

		void reloadShaders();

		default void details(List<SettingRow> rows) {}
		default void back() {}
		default void jump(SettingsTab tab, String field) {}
		default void fold(Header header) {}
		default void previewHud() {}
		default void resetDistances() {}
		default void confirmClear(Runnable action) { action.run(); }

		/** Copies a plain-text diagnostics summary to the system clipboard. */
		default void copyDiagnosticsReport() {}

		/** The user changed {@code binding}'s value. */
		void changed(Binding<?> binding);

		/** Runs an edit of several settings as one step for Undo. */
		default void bulkEdit(Runnable edit) {
			edit.run();
		}

		/** Current search query; matching words in row labels are tinted. Empty when not searching. */
		default String highlight() {
			return "";
		}

		/** Shader-backed visuals changed since the last reload. */
		default boolean shadersDirty() {
			return false;
		}

		/** Whether {@code fieldId} has a restart-gated change pending since startup. */
		default boolean restartPending(String fieldId) {
			return false;
		}

		/** Whether shader-backed {@code fieldId} differs from the currently loaded shaders. */
		default boolean shaderPending(String fieldId) {
			return shadersDirty();
		}

		/** Seconds since the previous frame, for easing row micro-interactions. */
		default double frameDtSeconds() {
			return 1.0;
		}

		/** Effective FPS cap right now (VSync counts as uncapped here), or 0 when uncapped. */
		default int targetFpsCap() {
			return 0;
		}
	}

	private static final BooleanSupplier ALWAYS_TRUE = () -> true;
	private static final BooleanSupplier ALWAYS_FALSE = () -> false;

	private BooleanSupplier enabled = ALWAYS_TRUE;

	abstract int height();

	void measure(Host host, int width) {}

	abstract void render(Host host, GuiGraphicsExtractor g, int x, int y, int w, int mouseX, int mouseY, boolean hovered);

	boolean mouseClicked(Host host, int x, int y, int w, double mouseX, double mouseY, int button) {
		return false;
	}

	boolean mouseDragged(Host host, int x, int w, double mouseX) {
		return false;
	}

	void mouseReleased(Host host) {}

	/** The page changed under a drag, so no release will come. Rows outlive the page they are shown on. */
	void dragCancelled() {}

	boolean activate(Host host) {
		return nudge(host, 1);
	}

	/** Arrow-key adjustment while hovered or focused; {@code dir} is -1 or +1. */
	boolean nudge(Host host, int dir) {
		return false;
	}

	/** Arrow-key adjustment; {@code coarse} (Shift) takes bigger steps where the control has them. */
	boolean nudge(Host host, int dir, boolean coarse) {
		return nudge(host, dir);
	}

	/** Ctrl+Arrow adjustment: jumps sliders to the nearest of min, default, or max. */
	boolean jumpEndpoint(Host host, int dir) {
		return false;
	}

	/** Title of the tooltip, or null when the row has nothing to describe. */
	Component title() {
		return null;
	}

	/** Cached plain text of {@link #title()} for zero-alloc search and rendering, or null. */
	String titleText() {
		Component t = title();
		return t == null ? null : t.getString();
	}

	Component description() {
		return null;
	}

	Component narration() { return title(); }

	/** What a search looks through besides the title. */
	Component searchText() {
		return description();
	}

	/** "Default: ..." text for the tooltip, or null. */
	Component defaultText() {
		return null;
	}

	/** Whether hovering the row shows the tooltip. */
	boolean hasTooltip() {
		return title() != null;
	}

	final SettingRow enabledWhen(BooleanSupplier condition) {
		this.enabled = condition;
		return this;
	}

	final boolean enabled() {
		return enabled.getAsBoolean();
	}

	boolean interactive() {
		return false;
	}

	/** Whether Up/Down keyboard navigation can land on this row (disabled option rows stay inspectable). */
	boolean focusable() {
		return interactive();
	}

	/** Width of the control column on the right of an option row. */
	static int controlWidth(int rowW) {
		return Math.max(96, Math.min(170, rowW * 2 / 5));
	}

	/** Live frame-time graph card for the Diagnostics page. */
	static SettingRow frametimeGraph() {
		return new FrametimeGraph();
	}

	/**
	 * Draws {@code text} and re-tints every case-insensitive occurrence of each word of
	 * {@code query} in the accent color, underlined.
	 */
	static void drawHighlighted(Font font, GuiGraphicsExtractor g, String text, int x, int y, int color, String query) {
		g.text(font, text, x, y, color, false);
		if (query.isEmpty() || text.isEmpty()) {
			return;
		}
		int start = 0;
		int len = query.length();
		while (start < len) {
			while (start < len && Character.isWhitespace(query.charAt(start))) {
				start++;
			}
			int end = start;
			while (end < len && !Character.isWhitespace(query.charAt(end))) {
				end++;
			}
			if (end > start) {
				String word = query.substring(start, end);
				for (int at = UiTheme.indexOfIgnoreCase(text, word, 0); at >= 0; at = UiTheme.indexOfIgnoreCase(text, word, at + word.length())) {
					int mx = x + font.width(text.substring(0, at));
					String match = text.substring(at, at + word.length());
					int mw = font.width(match);
					g.text(font, match, mx, y, colors.ink, false);
					g.fill(mx, y + font.lineHeight - 1, mx + mw, y + font.lineHeight, colors.ink);
				}
			}
			start = end;
		}
	}

	// --- section header ---

	/** Section headings use a colored title so the margin stays clear for modified settings. */
	/** Wrapped, selectable help in the scrolling list. Long previews never cover adjacent actions. */
	static final class Note extends SettingRow {
		private final Component text;
		private List<net.minecraft.util.FormattedCharSequence> lines = List.of();
		private int lineHeight;

		Note(Component text) { this.text = text; }

		@Override void measure(Host host, int width) {
			lineHeight = host.font().lineHeight + 2;
			lines = host.font().split(text, Math.max(1, width - 22));
		}

		@Override int height() { return lines.size() * lineHeight + 10; }
		@Override Component title() { return text; }
		@Override boolean hasTooltip() { return false; }
		@Override boolean focusable() { return true; }

		@Override void render(Host host, GuiGraphicsExtractor g, int x, int y, int w, int mx, int my, boolean hovered) {
			for (var line : lines) {
				g.text(host.font(), line, x + 11, y + 5, colors.secondary, false);
				y += lineHeight;
			}
		}
	}

	static final class Header extends SettingRow {
		private boolean foldable;
		boolean collapsed;

		static Header advanced(String key) {
			Header header = new Header(key);
			header.foldable = true;
			header.collapsed = true;
			return header;
		}

		@Override boolean interactive() { return foldable; }
		@Override boolean activate(Host host) {
			if (!foldable) return false;
			collapsed = !collapsed;
			cachedMaxW = -1;
			host.fold(this);
			return true;
		}

		@Override boolean mouseClicked(Host host, int x, int y, int w, double mx, double my, int button) {
			return button == InputConstants.MOUSE_BUTTON_LEFT && my >= y + GAP && activate(host);
		}

		static final int GAP = 10;

		final Component title;
		private final boolean labelled;
		private Language cachedLang;
		private String cachedTitleText;
		private Font cachedFont;
		private int cachedMaxW = -1;
		private String cachedFitted = "";

		static Header group(String key) {
			return new Header(Component.translatable(key), false);
		}

		Header(String key) {
			this(Component.translatable(key));
		}

		Header(Component title) {
			this(title, true);
		}

		private Header(Component title, boolean labelled) {
			this.title = title;
			this.labelled = labelled;
		}

		@Override Component narration() {
			return !foldable ? title : Component.translatable(collapsed ? "ephemera.ui.expand" : "ephemera.ui.collapse", title);
		}

		String headerText() {
			Language lang = Language.getInstance();
			if (cachedLang != lang) {
				cachedLang = lang;
				cachedTitleText = title.getString();
				cachedMaxW = -1;
			}
			return cachedTitleText;
		}

		@Override
		int height() {
			return GAP + (labelled ? HEIGHT : 0);
		}

		@Override
		void render(Host host, GuiGraphicsExtractor g, int x, int y, int w, int mouseX, int mouseY, boolean hovered) {
			if (!labelled) return;
			Font font = host.font();
			int lineY = y + GAP;
			int textY = UiTheme.centerY(font, lineY, HEIGHT) - 1;
			String raw = headerText();
			int maxW = w - 13;
			if (font != cachedFont || maxW != cachedMaxW) {
				cachedFont = font;
				cachedMaxW = maxW;
				cachedFitted = UiTheme.fit(font, foldable ? (collapsed ? "+  " : "−  ") + raw : raw, maxW);
			}
			g.text(font, cachedFitted, x + 11, textY, colors.ink, false);
			g.fill(x + 10, y + GAP + HEIGHT - 1, x + w - 10, y + GAP + HEIGHT, colors.divider);
		}
	}

	// --- option rows ---

	abstract static class OptionRow<T> extends SettingRow {
		/** Indent for rows that depend on an earlier parent option, with a 1 px left guide line. */
		private static final int DEPENDENT_INDENT = 8;

		/** What a pending change on this row still waits for before it takes effect. */
		enum Gate {
			NONE, RESTART, SHADER
		}

		/** Config fields whose change only lands when core shaders reload (see ShaderSettings). */
		static final Set<String> SHADER_FIELDS = Set.of(
			"visualSmoothFog", "visualGradientDithering", "visualDitherStrength",
			"visualAtmosphericHorizon", "visualHeldWorldLight");

		final Binding<T> binding;
		private final Gate gate;
		/** Eased hover highlight, 0..1, so fast mouse sweeps glide instead of strobing. */
		double hoverAnim;
		private Component disabledReason;
		private Supplier<String> parentFieldId;
		VideoLayout.Control control = new VideoLayout.Control(0, 0);
		private Font cachedLabelFont;
		private int cachedLabelMaxW = -1;
		private String cachedLabelRaw;
		private String cachedLabelFitted = "";
		private Language cachedDefaultLang;
		private Component cachedDefaultText;

		OptionRow(Binding<T> binding) {
			this.binding = binding;
			this.gate = gateFor(binding.id());
		}

		/** Whether {@code fieldId} needs a restart, a shader reload, or neither, to apply. */
		static Gate gateFor(String fieldId) {
			if ("options.graphicsApi".equals(fieldId) || EphemeraSettingsScreen.RestartGate.requiresRestart(fieldId)) {
				return Gate.RESTART;
			}
			return SHADER_FIELDS.contains(fieldId) ? Gate.SHADER : Gate.NONE;
		}

		/** Which gate this row sits behind, for the tooltip status tag. */
		Gate gate() {
			return gate;
		}

		/** Whether this row's pending change is waiting on a restart or shader reload right now. */
		boolean gatePending(Host host) {
			if (!enabled()) {
				return false;
			}
			return switch (gate) {
				case RESTART -> host.restartPending(binding.id());
				case SHADER -> host.shaderPending(binding.id());
				case NONE -> false;
			};
		}

		@Override
		int height() {
			return HEIGHT + control.drop();
		}

		int indent() {
			return parentFieldId == null ? 0 : DEPENDENT_INDENT;
		}

		@Override
		boolean interactive() {
			return enabled();
		}

		@Override
		boolean focusable() {
			return true;
		}

		OptionRow<T> dependsOn(String fieldId, BooleanSupplier condition) {
			this.parentFieldId = () -> fieldId;
			enabledWhen(condition);
			return this;
		}

		OptionRow<T> dependsOn(Supplier<String> fieldId, BooleanSupplier condition) {
			this.parentFieldId = fieldId;
			enabledWhen(condition);
			return this;
		}

		/** Whether a value set now counts, at the latest once the option it depends on is on. */
		boolean settable() {
			return enabled() || disabledReason == null && parentFieldId != null;
		}

		/** "Requires: <Parent>" tooltip note when disabled solely because a parent option is off. */
		String requiresNote() {
			if (enabled() || disabledReason != null || parentFieldId == null) {
				return null;
			}
			String field = parentFieldId.get();
			if (field == null || field.isEmpty()) {
				return null;
			}
			Component parentLabel = Component.translatable("ephemera.option." + field);
			return Language.getInstance().has("ephemera.ui.requires")
				? Component.translatable("ephemera.ui.requires", parentLabel).getString()
				: "Requires: " + parentLabel.getString();
		}

		@Override
		Component title() {
			return binding.label();
		}

		@Override
		String titleText() {
			return binding.labelText();
		}

		@Override
		Component description() {
			return disabledReason != null ? disabledReason : binding.description();
		}

		String parentId() {
			return parentFieldId == null ? null : parentFieldId.get();
		}

		@Override Component searchText() {
			Component help = binding.description();
			String key = "ephemera.search." + binding.id();
			return Language.getInstance().has(key)
				? Component.translatable(key).append(" ").append(help == null ? Component.literal("") : help)
				: help;
		}

		@Override Component narration() {
			var result = Component.literal(titleText() + ", " + binding.formatText(binding.get()));
			if (!enabled()) {
				String reason = requiresNote();
				result.append(", ").append(reason != null ? reason : disabledReason != null
					? disabledReason.getString() : Component.translatable("ephemera.status.unavailable").getString());
			}
			return result;
		}

		/** Page reset already showed these exact values and any history warning. */
		void resetReviewed(Host host) {
			if (binding.modified()) {
				binding.set(binding.defaultValue());
				host.changed(binding);
			}
		}

		void disable(Component reason) {
			disabledReason = reason;
			enabledWhen(ALWAYS_FALSE);
		}

		@Override
		Component defaultText() {
			Language lang = Language.getInstance();
			if (cachedDefaultLang != lang || cachedDefaultText == null) {
				cachedDefaultLang = lang;
				cachedDefaultText = Component.translatable("ephemera.ui.default", binding.format(binding.defaultValue()));
			}
			return cachedDefaultText;
		}

		void set(Host host, T value) {
			if (!Objects.equals(value, binding.get())) {
				binding.set(value);
				host.changed(binding);
			}
		}

		/** Puts the option back to its default; false when it already is or the row is disabled. */
		boolean reset(Host host) {
			if (!enabled() || !binding.modified()) {
				return false;
			}
			set(host, binding.defaultValue());
			return true;
		}

		/**
		 * Hover highlight, modified pill and the label, which is cut short so it
		 * ends at {@code labelRight}. The backdrop eases between idle and hover, and the modified
		 * pill turns amber when the pending change still needs a restart or shader reload.
		 */
		void frame(Host host, GuiGraphicsExtractor g, int x, int y, int w, boolean hovered, int labelRight) {
			boolean on = enabled();
			hoverAnim = UiTheme.approach(hoverAnim, hovered && on ? 1.0 : 0.0, host.frameDtSeconds(), 0.005);
			if (hoverAnim > 0) VideoSurface.draw(g, x + 2, y + 1, w - 4, height() - 2, 6,
				UiTheme.withAlpha(colors.card, hoverAnim), 0);
			boolean pendingGate = on && gatePending(host);
			if (binding.modified() || pendingGate) {
				VideoSurface.draw(g, x + 3, y + BOX_H / 2 - 4, 2, 8, 1, pillColor(on, pendingGate), 0);
			}
			int labelX = x + VideoLayout.LABEL_X + indent();
			if (parentFieldId != null) {
				g.fill(x + 7, y, x + 8, y + height() - 1, colors.divider);
			}
			Font font = host.font();
			if ((pendingGate || host.appliesOnClose(binding)) && labelRight - labelX > 66) {
				String badge = Component.translatable(!pendingGate ? "ephemera.ui.onClose" : gate == Gate.RESTART ? "ephemera.ui.restartShort" : "ephemera.ui.reloadShort").getString();
				int width = font.width(badge);
				if (width + 40 < labelRight - labelX) {
					g.text(font, badge, labelRight - width, UiTheme.centerY(font, y, BOX_H), UiTheme.WARN, false);
					labelRight -= width + 5;
				}
			}
			int maxLabelW = Math.max(0, labelRight - labelX);
			String rawLabel = binding.labelText();
			String text;
			if (font == cachedLabelFont && maxLabelW == cachedLabelMaxW && rawLabel.equals(cachedLabelRaw)) {
				text = cachedLabelFitted;
			} else {
				text = UiTheme.fit(font, rawLabel, maxLabelW);
				cachedLabelFont = font;
				cachedLabelMaxW = maxLabelW;
				cachedLabelRaw = rawLabel;
				cachedLabelFitted = text;
			}
			drawHighlighted(font, g, text, labelX, UiTheme.centerY(font, y, BOX_H), on ? colors.text : colors.muted,
				on ? host.highlight() : "");
		}

		/** The 2 px pill marking a modified or pending-gate option; amber while a restart or shader reload is pending. */
		private static int pillColor(boolean on, boolean pendingGate) {
			if (!on) {
				return colors.muted;
			}
			return pendingGate ? UiTheme.WARN : colors.marker;
		}

		int controlX(int x, int w) {
			return x + w - control.width() - VideoLayout.PAD;
		}
	}

	static final class Toggle extends OptionRow<Boolean> {
		private static final int TRACK_W = 28;
		private static final int TRACK_H = 14;

		/** Knob position, 0 = off to 1 = on, eased per frame. */
		private double knobAnim;

		@Override void set(Host host, Boolean value) {
			if (!value && binding.get() && binding.id().equals("stutterRecorder")
					&& com.ephemera.visuals.VisualsDiagnostics.pinned()) {
				host.confirmClear(() -> super.set(host, false));
			} else {
				super.set(host, value);
			}
		}

		/** A replacement mod owns this feature. Keep the saved on switch usable until turned off. */
		void allowSwitchOff(Component reason) {
			disable(reason);
			enabledWhen(binding::get);
		}

		Toggle(Binding<Boolean> binding) {
			super(binding);
			// Start at the current value so freshly built pages do not animate their switches.
			this.knobAnim = Boolean.TRUE.equals(binding.get()) ? 1.0 : 0.0;
		}

		@Override
		void render(Host host, GuiGraphicsExtractor g, int x, int y, int w, int mouseX, int mouseY, boolean hovered) {
			boolean on = Boolean.TRUE.equals(binding.get());
			boolean active = enabled();
			knobAnim = UiTheme.approach(knobAnim, on ? 1.0 : 0.0, host.frameDtSeconds(), 0.005);
			int tx = x + w - TRACK_W - VideoLayout.PAD;
			frame(host, g, x, y, w, hovered, tx - VideoLayout.PAD);
			int ty = y + (BOX_H - TRACK_H) / 2;
			int track = UiTheme.lerpColor(colors.sunken, colors.marker, active ? knobAnim : knobAnim * .35);
			int rim = UiTheme.lerpColor(track, colors.text, active ? .45 * (1 - knobAnim) + .18 * hoverAnim : .2);
			VideoSurface.draw(g, tx, ty, TRACK_W, TRACK_H, 7, track, rim);
			int knob = TRACK_H - 4;
			int scale = Minecraft.getInstance().getWindow().getGuiScale();
			float travel = Math.round((TRACK_W - knob - 4) * (float) knobAnim * scale) / (float) scale;
			g.pose().pushMatrix();
			g.pose().translate(travel, 0);
			int kx = tx + 2;
			VideoSurface.draw(g, kx, ty + 2, knob, knob, 5,
				active ? UiTheme.lerpColor(colors.secondary, colors.thumb, knobAnim) : colors.muted, 0);
			g.pose().popMatrix();
		}

		@Override
		boolean mouseClicked(Host host, int x, int y, int w, double mouseX, double mouseY, int button) {
			return button == InputConstants.MOUSE_BUTTON_LEFT && activate(host);
		}

		@Override
		boolean activate(Host host) {
			if (!enabled()) {
				return false;
			}
			set(host, !Boolean.TRUE.equals(binding.get()));
			return true;
		}

		@Override
		boolean nudge(Host host, int dir) {
			if (!enabled()) {
				return false;
			}
			set(host, dir > 0);
			return true;
		}
	}

	/** Maps a binding's values onto the 0..1 slider track. */
	interface SliderModel<T> {
		double toFraction(T value);

		T fromFraction(double fraction);

		/** Number of discrete stops, or 0 when there are too many to mark. */
		int stops();

		/** Total discrete stop count (for proportional Shift-arrow stepping), or 0 if continuous/unknown. */
		default int totalStops() {
			return stops();
		}

		T step(T value, int dir);

		/** Show single-step buttons when dragging intentionally skips intermediate values. */
		default boolean fineControls() {
			return false;
		}

		/** Ephemera config number field over a closed range with a fixed step. */
		static SliderModel<Number> range(double min, double max, double step, boolean integer) {
			return new SliderModel<>() {
				@Override
				public double toFraction(Number value) {
					return (value.doubleValue() - min) / (max - min);
				}

				@Override
				public Number fromFraction(double fraction) {
					return snap(min + fraction * (max - min));
				}

				@Override
				public int stops() {
					long stops = Math.round((max - min) / step) + 1;
					return stops <= 17 ? (int) stops : 0;
				}

				@Override
				public int totalStops() {
					long stops = Math.round((max - min) / step) + 1;
					return stops > 0 && stops <= Integer.MAX_VALUE ? (int) stops : 0;
				}

				@Override
				public Number step(Number value, int dir) {
					return snap(value.doubleValue() + dir * step);
				}

				private Number snap(double raw) {
					double snapped = Math.max(min, Math.min(max, min + Math.round((raw - min) / step) * step));
					return integer ? (Number) (int) Math.round(snapped) : (Number) (float) (Math.round(snapped * 1000.0) / 1000.0);
				}
			};
		}

		/** A vanilla sliderable value set, including GUI Scale's lazily bounded range. */
		static <T> SliderModel<T> vanilla(OptionInstance.SliderableValueSet<T> values) {
			return new SliderModel<>() {
				@Override
				public double toFraction(T value) {
					return values.toSliderValue(value);
				}

				@Override
				public T fromFraction(double fraction) {
					return values.fromSliderValue(fraction);
				}

				@Override
				public int stops() {
					if (values instanceof OptionInstance.IntRangeBase range) {
						int stops = range.maxInclusive() - range.minInclusive() + 1;
						return stops <= 17 ? stops : 0;
					}
					return 0;
				}

				@Override
				public int totalStops() {
					if (values instanceof OptionInstance.IntRangeBase range) {
						return Math.max(0, range.maxInclusive() - range.minInclusive() + 1);
					}
					return 0;
				}

				@Override
				public T step(T value, int dir) {
					return (dir > 0 ? values.next(value) : values.previous(value)).orElse(value);
				}
			};
		}
	}

	static final class Slider<T> extends OptionRow<T> {
		static final int KNOB_W = 6;
		/** Shift+arrow moves this many steps. */
		private static final int COARSE_STEPS = 5;
		private static final int STEP_W = 14;
		private static final int MATCH_W = 18;
		private static final int MATCH_GAP = 2;

		private boolean showMatch(Host host, int w) {
			return w >= 280 && binding instanceof FrameRateLimitBinding && FrameRateLimitBinding.canMatch(host.displayHz());
		}

		static boolean overMatch(double mouseX, int left) {
			return mouseX >= left - MATCH_GAP - MATCH_W && mouseX < left - MATCH_GAP;
		}

		private final SliderModel<T> model;

		/** Only raw numeric config values and the frame limit have unambiguous input units. */
		void addEntry(List<SettingRow> rows) {
			if (!(binding instanceof Binding.Config<?> || binding instanceof FrameRateLimitBinding)) return;
			boolean fps = binding instanceof FrameRateLimitBinding;
			double lo = fps ? 10 : ((Number) model.fromFraction(0)).doubleValue();
			double hi = fps ? 1000 : ((Number) model.fromFraction(1)).doubleValue();
			int scale = "visualHeldWorldLightStrength".equals(binding.id()) ? 100 : 1;
			rows.add(new Note(Component.translatable(scale == 100 ? "ephemera.note.percent" : "ephemera.note.number",
				(float) (lo * scale), (float) (hi * scale))));
			rows.add(new NumberEntry(number -> {
				number /= scale;
				if (number < lo || number > hi || fps && number != Math.rint(number)) return null;
				@SuppressWarnings("unchecked")
				T next = fps ? (T) Integer.valueOf((int) number) : model.fromFraction((number - lo) / (hi - lo));
				return host -> { host.back(); set(host, next); };
			}));
		}
		private final boolean deferred;
		private boolean dragging;
		private T pending;
		/** Eased knob brightness, 0..1, up while hovered or dragged. */
		private double knobGlow;
		/** Eased filled-track brighten, 0..1, up while dragging. */
		private double dragGlow;
		private int valueRoom;
		private int valueBox;
		private Font cachedValFont;
		private int cachedValRoom = -1;
		private Object cachedValObj;
		private boolean cachedValValid;
		private String cachedValText = "";

		Slider(Binding<T> binding, SliderModel<T> model, boolean deferred) {
			super(binding);
			this.model = model;
			this.deferred = deferred;
		}

		T shown() {
			return pending != null ? pending : binding.get();
		}

		@Override
		void dragCancelled() {
			dragging = false;
			pending = null;
		}

		@Override
		void measure(Host host, int w) {
			Font font = host.font();
			int label = font.width(binding.label());
			int value = Math.max(font.width(binding.format(shown())), font.width(binding.format(binding.defaultValue())));
			int buttons = showMatch(host, w) ? MATCH_W + MATCH_GAP : 0;
			// Align common values and leave space for longer endpoints (Unlimited, percentages, etc.).
			int ends = Math.max(font.width(binding.format(model.fromFraction(0))),
				font.width(binding.format(model.fromFraction(1))));
			valueBox = Math.max(VideoLayout.VALUE_WIDTH, Math.max(value, ends) + 10);
			control = VideoLayout.slider(w, indent(), label, valueBox, buttons);
			int room = w - VideoLayout.LABEL_X - indent() - 2 * VideoLayout.PAD;
			if (control.drop() > 0) valueBox = Math.min(valueBox, Math.max(room / 2, room - label));
			valueRoom = Math.max(0, valueBox - 8);
		}

		@Override
		int controlX(int x, int w) {
			return super.controlX(x, w) - (control.drop() == 0 ? valueBox + VideoLayout.PAD : 0);
		}

		private int trackX(int x, int w) {
			return controlX(x, w) + 3 + (model.fineControls() ? STEP_W : 0);
		}

		private int trackW() {
			return control.width() - 6 - (model.fineControls() ? 2 * STEP_W : 0);
		}

		static int stepDirection(double mouseX, int left, int width) {
			double dx = mouseX - left;
			if (dx < 0 || dx >= width) return 0;
			if (dx < STEP_W) return -1;
			return dx >= width - STEP_W ? 1 : 0;
		}

		private static void stepButton(GuiGraphicsExtractor g, int left, int cy, boolean plus, boolean hover, boolean active) {
			VideoSurface.draw(g, left, cy - 7, STEP_W, 14, 7, active && hover ? colors.selection : colors.sunken, 0);
			int color = !active ? colors.muted : hover ? colors.text : colors.ink;
			int cx = left + STEP_W / 2;
			VideoSurface.stroke(g, cx, cy, 3, false, color);
			if (plus) VideoSurface.stroke(g, cx, cy, 3, true, color);
		}

		/** Knob center for {@code frac}: the knob stays fully on the track at both ends. */
		static int knobCenter(int tx, int tw, double frac) {
			return tx + KNOB_W / 2 + (int) Math.round(frac * (tw - KNOB_W));
		}

		/** Inverse of {@link #knobCenter}: the knob centers under the cursor, no end dead zones. */
		static double fractionAt(double mouseX, int tx, int tw) {
			return Math.max(0.0, Math.min(1.0, (mouseX - tx - KNOB_W / 2.0) / Math.max(1, tw - KNOB_W)));
		}

		@Override
		void render(Host host, GuiGraphicsExtractor g, int x, int y, int w, int mouseX, int mouseY, boolean hovered) {
			boolean active = enabled();
			Font font = host.font();
			T value = shown();
			String valueText;
			if (cachedValValid && font == cachedValFont && valueRoom == cachedValRoom && Objects.equals(value, cachedValObj)) {
				valueText = cachedValText;
			} else {
				valueText = UiTheme.fit(font, binding.formatText(value), valueRoom);
				cachedValFont = font;
				cachedValRoom = valueRoom;
				cachedValObj = value;
				cachedValText = valueText;
				cachedValValid = true;
			}
			boolean match = showMatch(host, w);
			int valueLeft = x + w - VideoLayout.PAD - valueBox;
			int labelRight = control.drop() > 0 ? valueLeft : controlX(x, w) - (match ? MATCH_W + MATCH_GAP : 0);
			frame(host, g, x, y, w, hovered, labelRight - VideoLayout.PAD);
			VideoSurface.draw(g, valueLeft, y + 3, valueBox, BOX_H - 6, 4, colors.sunken,
				dragging ? colors.ink : colors.fieldBorder);
			VideoFont.centered(g, font, valueText, valueLeft, y, valueBox, BOX_H, active ? colors.text : colors.muted);
			y += control.drop();
			hovered &= mouseY >= y;
			double dt = host.frameDtSeconds();
			knobGlow = UiTheme.approach(knobGlow, active && (dragging || hovered) ? 1.0 : 0.0, dt, 0.005);
			dragGlow = UiTheme.approach(dragGlow, dragging ? 1.0 : 0.0, dt, 0.005);
			int tx = trackX(x, w);
			int tw = trackW();
			int cy = y + BOX_H / 2;
			if (match) {
				int bx = controlX(x, w) - MATCH_W - MATCH_GAP;
				boolean over = hovered && overMatch(mouseX, controlX(x, w));
				boolean selected = value instanceof Integer cap && cap == host.displayHz();
				VideoSurface.draw(g, bx, cy - 7, MATCH_W, 14, 4, selected ? colors.action : over ? colors.hover : colors.sunken, 0);
				VideoFont.centered(g, font, "Hz", bx, y, MATCH_W, BOX_H, selected ? colors.onAction : over ? colors.text : colors.ink);
			}
			if (model.fineControls()) {
				int left = controlX(x, w);
				int width = control.width();
				int dir = hovered ? stepDirection(mouseX, left, width) : 0;
				stepButton(g, left, cy, false, dir < 0, active && !Objects.equals(model.step(value, -1), value));
				stepButton(g, left + width - STEP_W, cy, true, dir > 0, active && !Objects.equals(model.step(value, 1), value));
			}
			double frac = Math.max(0.0, Math.min(1.0, model.toFraction(value)));
			int center = knobCenter(tx, tw, frac);
			// The two end caps meet underneath the grip. Neither end extends past
			// the grip at the limits, and no background bleeds through the filled arc.
			int half = KNOB_W / 2 - 1;
			if (center < tx + tw - KNOB_W / 2) {
				VideoSurface.draw(g, center - half, cy - 2, tx + tw - 1 - center + half, 4, 2,
					active ? colors.track : colors.tick, 0);
			}
			if (center > tx + KNOB_W / 2) {
				VideoSurface.draw(g, tx + 1, cy - 2, center + half - tx - 1, 4, 2,
					active ? UiTheme.lerpColor(colors.marker, colors.ink, dragGlow) : colors.tick, 0);
			}
			int stops = model.stops();
			if (stops > 2) {
				for (int i = 0; i < stops; i++) {
					int sx = knobCenter(tx, tw, (double) i / (stops - 1));
					if (sx > center + half) {
						VideoSurface.stroke(g, sx, cy, 1, true, colors.tick);
					}
				}
			}
			// Keep the default notch inside the track, including at the two end caps.
			if (binding.modified()) {
				double defFrac = Math.max(0.0, Math.min(1.0, model.toFraction(binding.defaultValue())));
				int defX = knobCenter(tx, tw, defFrac);
				if (Math.abs(defX - center) > KNOB_W / 2) {
					VideoSurface.stroke(g, defX, cy, 2, true, colors.muted);
				}
			}
			VideoSurface.draw(g, center - half, cy - 7, half * 2, 14, half,
				active ? UiTheme.lerpColor(colors.marker, colors.ink, knobGlow) : colors.muted, 0);
		}

		@Override
		boolean mouseClicked(Host host, int x, int y, int w, double mouseX, double mouseY, int button) {
			if (mouseY < y + control.drop()) return false;
			if (button == InputConstants.MOUSE_BUTTON_LEFT && showMatch(host, w) && overMatch(mouseX, controlX(x, w))) {
				return FrameRateLimitBinding.matchDisplay(this, host);
			}
			if (button != InputConstants.MOUSE_BUTTON_LEFT || !enabled() || mouseX < controlX(x, w) - 2 || mouseX >= controlX(x, w) + control.width()) {
				return false;
			}
			if (model.fineControls()) {
				int left = controlX(x, w);
				int width = control.width();
				if (mouseX < left || mouseX >= left + width) return false;
				int dir = stepDirection(mouseX, left, width);
				if (dir != 0) return nudge(host, dir);
			}
			dragging = true;
			setFromMouse(host, x, w, mouseX);
			return true;
		}

		@Override
		boolean mouseDragged(Host host, int x, int w, double mouseX) {
			if (!dragging) {
				return false;
			}
			setFromMouse(host, x, w, mouseX);
			return true;
		}

		@Override
		void mouseReleased(Host host) {
			dragging = false;
			if (pending != null) {
				T value = pending;
				pending = null;
				set(host, value);
			}
		}

		@Override
		boolean nudge(Host host, int dir) {
			return nudge(host, dir, false);
		}

		/** Proportional Shift+arrow step count: at least 5, or ~10% of the slider's total stops. */
		static int coarseStepCount(int totalStops) {
			return Math.max(COARSE_STEPS, (totalStops + 5) / 10);
		}

		@Override
		boolean nudge(Host host, int dir, boolean coarse) {
			if (!enabled()) {
				return false;
			}
			T value = binding.get();
			int steps = coarse ? coarseStepCount(model.totalStops()) : 1;
			for (int i = steps; i > 0; i--) {
				T next = model.step(value, dir);
				if (Objects.equals(next, value)) {
					break;
				}
				value = next;
			}
			set(host, value);
			return true;
		}

		@Override
		boolean jumpEndpoint(Host host, int dir) {
			if (!enabled()) {
				return false;
			}
			double curFrac = model.toFraction(binding.get());
			double defFrac = Math.max(0.0, Math.min(1.0, model.toFraction(binding.defaultValue())));
			T target;
			if (dir < 0) {
				target = curFrac > defFrac + 1e-4 ? binding.defaultValue() : model.fromFraction(0.0);
			} else {
				target = curFrac < defFrac - 1e-4 ? binding.defaultValue() : model.fromFraction(1.0);
			}
			if (Objects.equals(target, binding.get())) {
				return false;
			}
			set(host, target);
			return true;
		}

		private void setFromMouse(Host host, int x, int w, double mouseX) {
			T next = model.fromFraction(fractionAt(mouseX, trackX(x, w), trackW()));
			if (deferred) {
				pending = next;
			} else {
				set(host, next);
			}
		}
	}

	/**
	 * Picks one of a short list. Up to three values that fit show as a segmented control; longer
	 * lists cycle: the left arrow steps back, the rest of the control (or a right click) forward.
	 */
	static final class Choice<T> extends OptionRow<T> {
		void addChoices(List<SettingRow> rows) {
			for (T value : values.get()) {
				Component label = binding.format(value);
				rows.add(new Action("choose", host -> {
					host.back();
					if (enabled() && values.get().contains(value)) set(host, value);
				}).labelledBy(() -> label));
			}
		}

		/** Width of the left-arrow hit region of a cycling control. */
		static final int ARROW_HIT = 18;

		private final Supplier<List<T>> values;
		/** Eased active segment index for segmented controls (-1 until first render). */
		private double segAnim = -1.0;
		private Font cachedChoiceFont;
		private List<T> cachedChoiceList;
		private int cachedChoiceCw = -1;
		private boolean cachedSegmented;
		private Component[] cachedSegmentLabels;
		private Object cachedCycleVal;
		private boolean cachedCycleValid;
		private String cachedCycleText = "";

		Choice(Binding<T> binding, Supplier<List<T>> values) {
			super(binding);
			this.values = values;
		}

		@Override Component searchText() {
			Component words = super.searchText();
			var result = Component.literal(words == null ? "" : words.getString());
			for (T value : values.get()) result.append(" ").append(binding.format(value));
			return result;
		}

		Choice(Binding<T> binding, List<T> values) {
			this(binding, () -> values);
		}

		@Override
		void measure(Host host, int w) {
			Font font = host.font();
			int widest = font.width(binding.format(binding.get()));
			for (T value : values.get()) widest = Math.max(widest, font.width(binding.format(value)));
			control = VideoLayout.choice(w, indent(), font.width(binding.label()), widest);
		}

		// Share the same rounded boundaries for drawing, animation and hit testing.
		private static int boundary(int width, int count, double index) {
			return (int) Math.round(width * index / count);
		}

		static int segmentPillX(int cx, int cw, int count, double animIdx) {
			if (count <= 1) return cx + 1;
			return cx + 1 + boundary(cw, count, Math.clamp(animIdx, 0, count - 1));
		}

		static int segmentPillW(int cx, int cw, int count, int pillX) {
			if (count <= 1) return Math.max(0, cw - 2);
			int index = (int) Math.round((pillX - cx - 1) * (double) count / cw);
			int width = boundary(cw, count, index + 1) - boundary(cw, count, index);
			return Math.max(0, Math.min(width - 2, cx + cw - 1 - pillX));
		}

		/** Step direction for a left click on a cycling control at {@code mouseX}. */
		static int clickDirection(double mouseX, int cx) {
			return mouseX < cx + ARROW_HIT ? -1 : 1;
		}

		/** Index {@code dir} steps from {@code index}, wrapping; -1 for an empty list. */
		static int stepIndex(int index, int dir, int size) {
			return size <= 0 ? -1 : Math.floorMod(Math.max(0, index) + dir, size);
		}

		private boolean segmented(Font font, List<T> list, int cw) {
			if (font == cachedChoiceFont && list == cachedChoiceList && cw == cachedChoiceCw) {
				return cachedSegmented;
			}
			cachedChoiceFont = font;
			cachedChoiceList = list;
			cachedChoiceCw = cw;
			cachedCycleValid = false;
			if (list.isEmpty() || list.size() > 3) {
				cachedSegmented = false;
				cachedSegmentLabels = null;
				return false;
			}
			int count = list.size();
			int seg = cw / count;
			Component[] labels = new Component[count];
			for (int i = 0; i < count; i++) {
				Component label = binding.format(list.get(i));
				int lw = font.width(label);
				if (lw + 8 > seg) {
					cachedSegmented = false;
					cachedSegmentLabels = null;
					return false;
				}
				labels[i] = label;
			}
			cachedSegmented = true;
			cachedSegmentLabels = labels;
			return true;
		}

		@Override
		void render(Host host, GuiGraphicsExtractor g, int x, int y, int w, int mouseX, int mouseY, boolean hovered) {
			int cx = controlX(x, w);
			frame(host, g, x, y, w, hovered, (control.drop() > 0 ? x + w : cx) - VideoLayout.PAD);
			Font font = host.font();
			List<T> list = values.get();
			boolean active = enabled() && !list.isEmpty();
			int cw = control.width();
			int cy = y + control.drop() + 2;
			int ch = BOX_H - 4;
			T current = binding.get();
			VideoSurface.draw(g, cx, cy, cw, ch, ch / 2, colors.sunken, colors.divider);
			if (segmented(font, list, cw)) {
				int count = list.size();
				int selectedIdx = list.indexOf(current);
				if (selectedIdx >= 0) {
					if (segAnim < 0.0 || segAnim > count - 1) {
						segAnim = selectedIdx;
					} else {
						segAnim = UiTheme.approach(segAnim, selectedIdx, host.frameDtSeconds(), 0.005);
					}
					int pillX = segmentPillX(cx, cw, count, segAnim);
					int pillW = segmentPillW(cx, cw, count, pillX);
					VideoSurface.draw(g, pillX, cy + 1, pillW, ch - 2, 9, active ? colors.action : colors.tick, 0);
				}
				for (int i = 0; i < count; i++) {
					int sx = cx + boundary(cw, count, i);
					int sw = cx + boundary(cw, count, i + 1) - sx;
					boolean selected = i == selectedIdx;
					boolean over = active && hovered && mouseX >= sx && mouseX < sx + sw && mouseY >= cy && mouseY < cy + ch;
					if (!selected && over) {
						VideoSurface.draw(g, sx + 1, cy + 1, sw - 2, ch - 2, 9, colors.hover, 0);
					}
					Component label = cachedSegmentLabels[i];
					int color = !active ? colors.muted : selected ? colors.onAction : over ? colors.text : colors.secondary;
					VideoFont.centered(g, font, label, sx, cy, sw, ch, color);
				}
				return;
			}
			boolean over = active && hovered && mouseY >= cy && mouseY < cy + ch && mouseX >= cx && mouseX < cx + cw;
			boolean overLeft = over && clickDirection(mouseX, cx) < 0;
			VideoFont.centered(g, font, "<", cx, cy, VideoLayout.ARROWS / 2, ch,
				overLeft ? colors.ink : active && hovered ? colors.text : colors.muted);
			VideoFont.centered(g, font, ">", cx + cw - VideoLayout.ARROWS / 2, cy, VideoLayout.ARROWS / 2, ch,
				over && !overLeft ? colors.ink : active && hovered ? colors.text : colors.muted);
			String text;
			if (cachedCycleValid && Objects.equals(current, cachedCycleVal)) {
				text = cachedCycleText;
			} else {
				text = UiTheme.fit(font, binding.formatText(current), cw - VideoLayout.ARROWS);
				cachedCycleVal = current;
				cachedCycleText = text;
				cachedCycleValid = true;
			}
			VideoFont.centered(g, font, text, cx, cy, cw, ch, active ? colors.text : colors.muted);
		}

		@Override
		boolean mouseClicked(Host host, int x, int y, int w, double mouseX, double mouseY, int button) {
			if ((button != InputConstants.MOUSE_BUTTON_LEFT && button != InputConstants.MOUSE_BUTTON_RIGHT) || !enabled() || mouseY < y + control.drop()) {
				return false;
			}
			List<T> list = values.get();
			if (list.isEmpty()) {
				return false;
			}
			int cx = controlX(x, w);
			int cw = control.width();
			if (button == InputConstants.MOUSE_BUTTON_LEFT && segmented(host.font(), list, cw) && mouseX >= cx && mouseX < cx + cw) {
				int idx = 0;
				while (idx + 1 < list.size() && mouseX >= cx + boundary(cw, list.size(), idx + 1)) idx++;
				set(host, list.get(idx));
				return true;
			}
			if (button == InputConstants.MOUSE_BUTTON_RIGHT) {
				return nudge(host, -1);
			}
			return nudge(host, mouseX >= cx ? clickDirection(mouseX, cx) : 1);
		}

		@Override
		boolean nudge(Host host, int dir) {
			if (!enabled()) {
				return false;
			}
			List<T> list = values.get();
			int idx = stepIndex(list.indexOf(binding.get()), dir, list.size());
			if (idx < 0) {
				return false;
			}
			set(host, list.get(idx));
			return true;
		}
	}

	// --- non-option rows ---

	static final class NumberEntry extends SettingRow {
		private final java.util.function.DoubleFunction<Consumer<Host>> parse;
		private String input = "";
		private boolean invalid;

		NumberEntry(java.util.function.DoubleFunction<Consumer<Host>> parse) { this.parse = parse; }
		@Override boolean interactive() { return true; }
		@Override int height() { return HEIGHT; }
		@Override boolean hasTooltip() { return false; }
		@Override Component title() { return Component.translatable(invalid ? "ephemera.ui.invalidNumber" : "ephemera.ui.enterNumber", input + "_"); }
		boolean type(int key) {
			if (input.length() >= 9 || !(key >= '0' && key <= '9' || key == '.' && !input.contains("."))) return false;
			invalid = false;
			input += (char) key;
			return true;
		}
		void erase() { invalid = false; if (!input.isEmpty()) input = input.substring(0, input.length() - 1); }
		@Override boolean activate(Host host) {
			if (input.isEmpty() || input.equals(".")) return true;
			var edit = parse.apply(Double.parseDouble(input));
			if (edit != null) edit.accept(host);
			else invalid = true;
			return true;
		}
		@Override boolean mouseClicked(Host host, int x, int y, int w, double mx, double my, int button) {
			return button == InputConstants.MOUSE_BUTTON_LEFT;
		}
		@Override void render(Host host, GuiGraphicsExtractor g, int x, int y, int w, int mx, int my, boolean hovered) {
			VideoSurface.draw(g, x + 4, y + 2, w - 8, BOX_H - 4, 5, colors.sunken, hovered ? colors.marker : colors.border);
			VideoFont.centered(g, host.font(), title(), x, y, w, BOX_H, colors.ink);
		}
	}

	static final class Action extends SettingRow {
		private final String id;
		private final Component label;
		private final Component description;
		private final BiConsumer<Action, Host> action;
		private Supplier<Component> liveDescription;
		private Supplier<Component> liveLabel;
		private long labelRefresh;
		private Consumer<Host> review;
		private static final Component REVIEW = Component.translatable("ephemera.ui.review");

		@Override boolean hasTooltip() {
			return review == null && !feedbackActive && (description != null || liveDescription != null);
		}

		Action reviewWith(Consumer<Host> open) {
			review = open;
			return this;
		}

		boolean review(Host host) {
			if (review == null) return false;
			review.accept(host);
			return true;
		}

		private int reviewWidth(Font font, int w) {
			return review == null ? 0 : Math.min(w / 3, font.width(REVIEW) + 20);
		}

		Action labelledBy(Supplier<Component> supplier) {
			liveLabel = supplier;
			return this;
		}
		private Component feedbackLabel;
		private long feedbackDurationNs;
		private long feedbackUntilNs;
		private boolean feedbackActive;
		private double hoverAnim;
		private Language cachedLang;
		private String cachedLabelText;
		private String cachedFeedbackText;
		private Font cachedFitFont;
		private int cachedFitW = -1;
		private boolean cachedFitFeedback;
		private String cachedFitted = "";
		private int cachedFittedW;

		Action(String id, Consumer<Host> action) {
			this(id, (row, host) -> action.accept(host));
		}

		Action(String id, BiConsumer<Action, Host> action) {
			this.id = id;
			this.label = Component.translatable("ephemera.action." + id);
			String tooltip = "ephemera.tooltip." + id;
			this.description = Language.getInstance().has(tooltip) ? Component.translatable(tooltip) : null;
			this.action = action;
		}

		Action withFeedback(String feedbackKey, long durationMs) {
			this.feedbackLabel = Component.translatable(feedbackKey);
			this.feedbackDurationNs = durationMs * 1_000_000L;
			return this;
		}

		/** Replaces the tooltip with one that is made when it shows. Search keeps the fixed text. */
		Action describedBy(Supplier<Component> description) {
			this.liveDescription = description;
			return this;
		}

		/** Shows {@code message} in place of the label for a moment. */
		void flash(Component message, long durationMs) {
			feedbackLabel = message;
			cachedLang = null;
			feedbackUntilNs = System.nanoTime() + durationMs * 1_000_000L;
			feedbackActive = true;
		}

		@Override
		int height() {
			return HEIGHT;
		}

		@Override
		boolean interactive() {
			return true;
		}

		@Override
		Component title() {
			return liveLabel == null ? label : liveLabel.get();
		}

		@Override
		Component description() {
			return liveDescription != null ? liveDescription.get() : description;
		}

		@Override
		Component searchText() {
			return description;
		}

		@Override
		void render(Host host, GuiGraphicsExtractor g, int x, int y, int w, int mouseX, int mouseY, boolean hovered) {
			int reviewW = reviewWidth(host.font(), w);
			if (reviewW > 0) {
				int rx = x + w - reviewW;
				VideoSurface.draw(g, rx, y + 2, reviewW - 4, BOX_H - 4, 6, colors.sunken,
					hovered && mouseX >= rx ? colors.marker : colors.border);
				VideoFont.centered(g, host.font(), UiTheme.fit(host.font(), REVIEW.getString(), reviewW - 8),
					rx, y, reviewW - 4, BOX_H, colors.ink);
				w -= reviewW;
				hovered &= mouseX < rx;
			}
			boolean pending = "reloadShaders".equals(id) && host.shadersDirty();
			boolean showingFeedback = feedbackActive && feedbackLabel != null && System.nanoTime() - feedbackUntilNs < 0L;
			if (!showingFeedback) {
				feedbackActive = false;
			}
			hoverAnim = UiTheme.approach(hoverAnim, hovered ? 1.0 : 0.0, host.frameDtSeconds(), 0.005);
			VideoSurface.draw(g, x + 4, y + 2, w - 8, BOX_H - 4, 7, UiTheme.lerpColor(colors.raised, colors.hover, hoverAnim),
				pending ? UiTheme.WARN : showingFeedback ? colors.marker : hovered ? colors.secondary : colors.border);
			Font font = host.font();
			Language lang = Language.getInstance();
			long now = System.nanoTime();
			if (cachedLang != lang || liveLabel != null && now >= labelRefresh) {
				labelRefresh = now + 100_000_000L;
				cachedLang = lang;
				cachedLabelText = title().getString();
				cachedFeedbackText = feedbackLabel != null ? feedbackLabel.getString() : "";
				cachedFitW = -1;
			}
			int maxW = w - 22;
			if (font != cachedFitFont || maxW != cachedFitW || showingFeedback != cachedFitFeedback) {
				String raw = showingFeedback ? cachedFeedbackText : cachedLabelText;
				cachedFitFont = font;
				cachedFitW = maxW;
				cachedFitFeedback = showingFeedback;
				cachedFitted = UiTheme.fit(font, raw, maxW);
				cachedFittedW = font.width(cachedFitted);
			}
			drawHighlighted(font, g, cachedFitted, x + (w - cachedFittedW) / 2, UiTheme.centerY(font, y, BOX_H),
				pending ? UiTheme.WARN : colors.text, showingFeedback ? "" : host.highlight());
		}

		@Override
		boolean mouseClicked(Host host, int x, int y, int w, double mouseX, double mouseY, int button) {
			if (button != InputConstants.MOUSE_BUTTON_LEFT) return false;
			if (review != null && mouseX >= x + w - reviewWidth(host.font(), w)) return review(host);
			return activate(host);
		}

		@Override
		boolean activate(Host host) {
			action.accept(this, host);
			if (feedbackLabel != null && feedbackDurationNs > 0L) {
				feedbackUntilNs = System.nanoTime() + feedbackDurationNs;
				feedbackActive = true;
			}
			return true;
		}
	}

	/** Live read-only line: label on the left, a colored value on the right. */
	static final class Stat extends SettingRow {
		private static final long REFRESH_INTERVAL_NS = 100_000_000L;

		private final Component label;
		private final Supplier<String> value;
		private final Supplier<Integer> color;
		private Supplier<Component> hint;
		private Supplier<FrameHitches.Timeline> timeline;
		private Supplier<MotionTiming.Timeline> motionTimeline;
		private Component cachedHint;
		private String fullValue = "";
		private int cachedColor = colors.text;
		private long refreshedAtNs;
		private String cachedLabelText = "";
		private String cachedShownLabel = "";
		private String cachedShownValue = "";
		private int cachedShownValueW;
		private int cachedWidth = -1;
		private Font cachedFont;
		private boolean truncated;

		Stat(String key, Supplier<String> value, Supplier<Integer> color) {
			this.label = Component.translatable(key);
			this.value = value;
			this.color = color;
		}

		Stat hintWhen(Supplier<Component> hint) {
			this.hint = hint;
			return this;
		}

		Stat withTimeline(Supplier<FrameHitches.Timeline> timeline) {
			this.timeline = timeline;
			return this;
		}

		FrameHitches.Timeline timeline() {
			return timeline == null ? null : timeline.get();
		}

		Stat withMotionTimeline(Supplier<MotionTiming.Timeline> timeline) {
			motionTimeline = timeline;
			return this;
		}

		MotionTiming.Timeline motionTimeline() {
			return motionTimeline == null ? null : motionTimeline.get();
		}

		long refreshedAtNs() {
			return refreshedAtNs;
		}

		@Override
		int height() {
			return HEIGHT;
		}

		@Override String titleText() { return label.getString(); }
		@Override Component searchText() { return null; }

		private Component activeHint() {
			return refreshedAtNs == 0 && hint != null ? hint.get() : cachedHint;
		}

		@Override
		Component title() {
			// Only searchable stats have an explanation. Truncated values already include
			// the full label in their tooltip, so don't print a duplicate heading.
			return hint != null && !truncated ? label : null;
		}

		@Override
		boolean focusable() {
			return hasTooltip();
		}

		/** Truncated lines or rows with an active explanatory hint show a tooltip. */
		@Override
		boolean hasTooltip() {
			return truncated || activeHint() != null;
		}

		@Override
		Component description() {
			Component note = activeHint();
			if (truncated && note != null) {
				return Component.literal(label.getString() + ": " + fullValue + " — " + note.getString());
			}
			if (note != null) {
				return note;
			}
			return truncated ? Component.literal(label.getString() + ": " + fullValue) : null;
		}

		/** Label width cap: its full width when both fit, otherwise never more than the value leaves (at least half). */
		static int labelRoom(int labelW, int valueW, int avail) {
			if (labelW + valueW <= avail) {
				return labelW;
			}
			return Math.min(labelW, Math.max(avail / 2, avail - valueW));
		}

		@Override
		void render(Host host, GuiGraphicsExtractor g, int x, int y, int w, int mouseX, int mouseY, boolean hovered) {
			Font font = host.font();
			int ty = UiTheme.centerY(font, y, HEIGHT);
			long now = System.nanoTime();
			boolean valueChanged = false;
			if (refreshedAtNs == 0L || now - refreshedAtNs >= REFRESH_INTERVAL_NS) {
				String nextVal = value.get();
				if (!Objects.equals(nextVal, fullValue)) {
					fullValue = nextVal != null ? nextVal : "";
					valueChanged = true;
				}
				cachedColor = color.get();
				cachedHint = hint == null ? null : hint.get();
				refreshedAtNs = now;
			}
			if (valueChanged || w != cachedWidth || font != cachedFont) {
				cachedLabelText = label.getString();
				int avail = w - 11 - 8 - 10;
				int labelW = font.width(cachedLabelText);
				cachedShownLabel = UiTheme.fit(font, cachedLabelText, labelRoom(labelW, font.width(fullValue), avail));
				cachedShownValue = UiTheme.fit(font, fullValue, avail - font.width(cachedShownLabel));
				cachedShownValueW = font.width(cachedShownValue);
				truncated = !cachedShownLabel.equals(cachedLabelText) || !cachedShownValue.equals(fullValue);
				cachedWidth = w;
				cachedFont = font;
			}
			boolean interactiveTip = truncated || activeHint() != null;
			if (hovered && interactiveTip) VideoSurface.draw(g, x, y, w, HEIGHT, 7, colors.card, 0);
			g.text(font, cachedShownLabel, x + 11, ty, colors.secondary, false);
			g.text(font, cachedShownValue, x + w - 8 - cachedShownValueW, ty, cachedColor, false);
		}
	}

	/**
	 * Frame-time graph showing the slowest frame in each time slice of the stats window with diamond
	 * point markers colored by budget (120/60 FPS), over faint reference lines at 8.33 ms, 16.67 ms,
	 * and the active FPS cap when one is set, plus a one-line Avg / 1% / 0.1% / p99 / peak summary.
	 * Reuses one sample buffer, so drawing allocates nothing beyond the summary refresh.
	 */
	static final class FrametimeGraph extends SettingRow {
		static final int GRAPH_H = 50;
		private static final int POINT_STEP = 5;
		private final float[] samples = new float[180];
		private int plotWidth = -1;
		private int pointCount;
		private float peakMs;
		private static final float MIN_SCALE_MS = 20f;
		private static final float MAX_SCALE_MS = 66.7f;

		private FrameMetrics.Snapshot summarized;
		private String summary = "";
		private String cachedTitle = "";
		private int cachedCapFps = -1;
		private String cachedCapLabel = "";
		private int cachedHoverHundredths = -1;
		private String cachedHoverLabel = "";
		private float heldScaleMs;

		@Override
		int height() {
			return GRAPH_H;
		}

		@Override
		Component title() {
			return UiTheme.tr("ephemera.stat.frameTime", "Frame Time");
		}

		@Override
		boolean hasTooltip() {
			return false;
		}

		/** Vertical scale in ms: a little headroom over the slowest frame, within 20..66.7 ms. */
		static float scaleMs(float peakMs) {
			return Math.max(MIN_SCALE_MS, Math.min(MAX_SCALE_MS, peakMs * 1.15f));
		}

		/** Plots a frame time in ms onto pixel row {@code yMin..yMax} (higher ms sits higher up). */
		static int plotY(float ms, float scale, int yMin, int yMax) {
			float clamped = Math.max(0f, Math.min(1f, ms / scale));
			return yMax - Math.round(clamped * (yMax - yMin));
		}

		/**
		 * Nearest plotted sample index for a cursor inside the graph trough, or {@code -1} when
		 * no samples are plotted or the cursor lies outside the horizontal plot bounds.
		 */
		static int hoveredSampleIndex(int mouseX, int rightPx, int pointStep, int count, int plotLeft, int plotRight) {
			if (count <= 0 || pointStep <= 0 || mouseX < plotLeft || mouseX >= plotRight) {
				return -1;
			}
			int fromRight = Math.round((rightPx - mouseX) / (float) pointStep);
			int idx = count - 1 - fromRight;
			return Math.max(0, Math.min(count - 1, idx));
		}

		/** Compact monotone hover readout for a single inspected frame sample (e.g. {@code "1.42 ms · 704 FPS"}). */
		static String formatHoveredSample(float ms) {
			if (!Float.isFinite(ms) || ms <= 0.0f) {
				return "0.00 ms";
			}
			int fps = Math.max(1, Math.round(1000.0f / ms));
			return String.format(Locale.ROOT, "%.2f ms · %d FPS", ms, fps);
		}

		private String hoveredReadout(float ms) {
			int hundredths = Float.isFinite(ms) && ms > 0.0f ? Math.round(ms * 100.0f) : 0;
			if (hundredths != cachedHoverHundredths) {
				cachedHoverHundredths = hundredths;
				cachedHoverLabel = formatHoveredSample(hundredths / 100.0f);
			}
			return cachedHoverLabel;
		}

		private void refreshPlot(int width) {
			FrameMetrics.Snapshot s = VisualsDiagnostics.snapshot();
			if (s == summarized && width == plotWidth) return;
			plotWidth = width;
			pointCount = VisualsDiagnostics.copySnapshotPeaks(samples, width);
			peakMs = 0f;
			for (int i = 0; i < pointCount; i++) peakMs = Math.max(peakMs, samples[i]);
			if (s != summarized) {
				summarized = s;
				summary = s.samples() == 0 ? "" : Component.translatable("ephemera.hud.graphSummary",
					String.format(Locale.ROOT, "%.0f", s.avgFps()),
					String.format(Locale.ROOT, "%.0f", s.onePercentLowFps()),
					s.hasPointOnePercentLow() ? String.format(Locale.ROOT, "%.0f", s.pointOnePercentLowFps()) : "...",
					String.format(Locale.ROOT, "%.1f", s.p99Ms()),
					String.format(Locale.ROOT, "%.1f", peakMs)).getString();
			}
		}

		@Override
		void render(Host host, GuiGraphicsExtractor g, int x, int y, int w, int mouseX, int mouseY, boolean hovered) {
			Font font = host.font();
			x += 5;
			w -= 10;
			VideoSurface.draw(g, x, y, w, GRAPH_H, 5, colors.raised, colors.divider);

			int labelW = font.width("120") + 6;
			int gx = x + 6;
			int gy = y + 4 + font.lineHeight + 2;
			int gw = w - 12 - labelW;
			int gh = y + GRAPH_H - 4 - gy;
			int innerW = gw - 2;
			int innerH = gh - 2;
			int availW = Math.max(0, innerW - 3);
			refreshPlot(availW / POINT_STEP + 1);
			int n = pointCount;
			int plotLeft = gx + 1;
			int plotRight = gx + gw - 1;
			int plotTop = gy + 1;
			int bottom = gy + gh - 1;
			int rightPx = plotRight - 2;
			boolean inPlot = hovered && n > 0 && mouseX >= plotLeft && mouseX < plotRight
				&& mouseY >= plotTop && mouseY < bottom;
			int inspectIdx = inPlot ? hoveredSampleIndex(mouseX, rightPx, POINT_STEP, n, plotLeft, plotRight) : -1;

			if (cachedTitle.isEmpty()) {
				cachedTitle = title().getString();
			}
			g.text(font, cachedTitle, x + 6, y + 3, colors.text, false);
			int nameEnd = x + 6 + font.width(cachedTitle) + 8;
			String headerRight = inspectIdx >= 0 ? hoveredReadout(samples[inspectIdx]) : summary;
			String stats = UiTheme.fit(font, headerRight, x + w - 6 - nameEnd);
			g.text(font, stats, x + w - 6 - font.width(stats), y + 3,
				inspectIdx >= 0 ? colors.text : colors.secondary, false);
			if (innerW <= 2 || innerH <= 2) {
				return;
			}

			float targetScale = scaleMs(peakMs);
			heldScaleMs = FrameBudget.heldPeakMs(heldScaleMs, targetScale, host.frameDtSeconds(), MIN_SCALE_MS, MAX_SCALE_MS);
			float scale = heldScaleMs;
			UiTheme.box(g, gx, gy, gw, gh, colors.sunken);
			// Inset by 1 px so the 3x3 diamond point markers stay cleanly inside the outer border.
			int yMin = plotTop + 1;
			int yMax = bottom - 2;
			int capFps = host.targetFpsCap();
			float budgetMs = capFps > 0 ? 1000f / capFps : 0f;
			int y60 = plotY(1000f / 60f, scale, yMin, yMax);
			int y120 = plotY(1000f / 120f, scale, yMin, yMax);
			int yTarget = -1;
			if (budgetMs > 0f) {
				if (budgetMs <= scale) {
					yTarget = plotY(budgetMs, scale, yMin, yMax);
					g.fill(plotLeft, yTarget, plotRight, yTarget + 1, UiTheme.withAlpha(colors.marker, 0.45));
				}
			} else {
				g.fill(plotLeft, y60, plotRight, y60 + 1, UiTheme.GRID);
				g.fill(plotLeft, y120, plotRight, y120 + 1, UiTheme.GRID);
			}
			if (inspectIdx >= 0) {
				int hx = rightPx - (n - 1 - inspectIdx) * POINT_STEP;
				if (hx >= plotLeft && hx < plotRight) {
					g.fill(hx, plotTop, hx + 1, bottom, UiTheme.withAlpha(colors.marker, 0.45));
				}
			}
			// Pass 1: unfilled connecting lines between consecutive samples.
			if (n > 1) {
				int prevX = rightPx - (n - 1) * POINT_STEP;
				int prevY = plotY(samples[0], scale, yMin, yMax);
				for (int i = 1; i < n; i++) {
					int px = rightPx - (n - 1 - i) * POINT_STEP;
					int py = plotY(samples[i], scale, yMin, yMax);
					int segColor = UiTheme.withAlpha(UiTheme.frameTimeColor(Math.max(samples[i - 1], samples[i]), budgetMs), 0.72);
					UiTheme.drawLine(g, prevX, prevY, px, py, segColor);
					prevX = px;
					prevY = py;
				}
			}
			// Pass 2: crisp 3x3 diamond point markers on top of the connecting line.
			for (int i = 0; i < n; i++) {
				int px = rightPx - (n - 1 - i) * POINT_STEP;
				int py = plotY(samples[i], scale, yMin, yMax);
				int color = UiTheme.frameTimeColor(samples[i], budgetMs);
				g.fill(px - 1, py, px + 2, py + 1, color);
				g.fill(px, py - 1, px + 1, py + 2, color);
				if (i == inspectIdx) {
					g.fill(px, py, px + 1, py + 1, colors.text);
				}
			}
			UiTheme.outline(g, gx, gy, gw, gh, colors.border);
			int lx = x + w - 6;
			if (capFps > 0) {
				if (capFps != cachedCapFps) {
					cachedCapFps = capFps;
					cachedCapLabel = Integer.toString(capFps);
				}
				int labelY = yTarget >= 0 ? yTarget - font.lineHeight / 2 : yMin;
				g.text(font, cachedCapLabel, lx - font.width(cachedCapLabel), labelY, colors.muted, false);
			} else {
				g.text(font, "60", lx - font.width("60"), y60 - font.lineHeight / 2, colors.muted, false);
				if (y120 - y60 >= font.lineHeight) {
					g.text(font, "120", lx - font.width("120"), y120 - font.lineHeight / 2, colors.muted, false);
				}
			}
			if (n == 0) {
				String waiting = "...";
				g.text(font, waiting, plotLeft + (innerW - font.width(waiting)) / 2, UiTheme.centerY(font, plotTop, innerH), colors.muted, false);
			}
		}
	}
}
