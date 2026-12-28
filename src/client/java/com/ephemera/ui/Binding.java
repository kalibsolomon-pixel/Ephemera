package com.ephemera.ui;

import com.ephemera.core.config.ConfigStore;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.mixin.client.ui.OptionInstanceAccessor;
import com.ephemera.mixin.client.ui.TooltipAccessor;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Where a settings row's value lives: a public {@link EphemeraConfig} field or a vanilla
 * {@link OptionInstance}. Rows only talk to this, so every control works for both.
 */
abstract class Binding<T> {
	/** Config field name or vanilla option key; identifies the setting in change callbacks. */
	abstract String id();

	abstract Component label();

	/** Cached resolved string for {@link #label()}, avoiding repeated {@code Component.getString()} allocations. */
	String labelText() {
		return label().getString();
	}

	/** Hover description for the current value, or null. */
	abstract Component description();

	abstract T get();

	abstract void set(T value);

	/** The value this setting had in {@code state}, rather than now. */
	abstract T valueIn(EphemeraSettingsScreen.UndoState state);

	abstract T defaultValue();

	/** Short display text for {@code value}, without the option's caption. */
	abstract Component format(T value);

	/** Cached plain text for {@link #format(Object)} to avoid {@code Component.getString()} allocations. */
	String formatText(T value) {
		return format(value).getString();
	}

	boolean isVanilla() {
		return false;
	}

	boolean modified() {
		return !Objects.equals(get(), defaultValue());
	}

	boolean equalsValue(Object other) {
		return Objects.equals(get(), other);
	}

	// --- Ephemera config field ---

	static final class Config<T> extends Binding<T> {
		private static final EphemeraConfig DEFAULTS = new EphemeraConfig();
		private static final int KIND_OBJECT = 0, KIND_BOOLEAN = 1, KIND_INT = 2, KIND_FLOAT = 3, KIND_DOUBLE = 4, KIND_LONG = 5;
		private static final Map<String, FieldMeta> META_CACHE = new ConcurrentHashMap<>();

		private static final class FieldMeta {
			final String name;
			final Field field;
			final VarHandle handle;
			final int kind;
			final Object defaultValue;
			final boolean defaultBool;
			final int defaultInt;
			final float defaultFloat;
			final double defaultDouble;
			final long defaultLong;
			final Component label;
			final String tooltipKey;
			private Language cachedLang;
			private String cachedLabelText;
			private Component cachedDescription;

			FieldMeta(String fieldName) {
				this.name = fieldName;
				try {
					this.field = EphemeraConfig.class.getField(fieldName);
					this.handle = MethodHandles.lookup().unreflectVarHandle(this.field);
				} catch (ReflectiveOperationException e) {
					throw new IllegalArgumentException("Unknown config field: " + fieldName, e);
				}
				Class<?> type = field.getType();
				if (type == boolean.class) {
					this.kind = KIND_BOOLEAN;
				} else if (type == int.class) {
					this.kind = KIND_INT;
				} else if (type == float.class) {
					this.kind = KIND_FLOAT;
				} else if (type == double.class) {
					this.kind = KIND_DOUBLE;
				} else if (type == long.class) {
					this.kind = KIND_LONG;
				} else {
					this.kind = KIND_OBJECT;
				}
				this.defaultValue = handle.get(DEFAULTS);
				this.defaultBool = kind == KIND_BOOLEAN && (boolean) handle.get(DEFAULTS);
				this.defaultInt = kind == KIND_INT ? (int) handle.get(DEFAULTS) : 0;
				this.defaultFloat = kind == KIND_FLOAT ? (float) handle.get(DEFAULTS) : 0f;
				this.defaultDouble = kind == KIND_DOUBLE ? (double) handle.get(DEFAULTS) : 0.0;
				this.defaultLong = kind == KIND_LONG ? (long) handle.get(DEFAULTS) : 0L;
				this.label = Component.translatable("ephemera.option." + fieldName);
				this.tooltipKey = "ephemera.tooltip." + fieldName;
			}

			void refreshLocale() {
				Language lang = Language.getInstance();
				if (cachedLang != lang) {
					cachedLang = lang;
					cachedLabelText = label.getString();
					cachedDescription = Language.getInstance().has(tooltipKey) ? Component.translatable(tooltipKey) : null;
				}
			}

			String labelText() {
				refreshLocale();
				return cachedLabelText;
			}

			Component description() {
				refreshLocale();
				return cachedDescription;
			}
		}

		private final EphemeraConfig cfg;
		private final FieldMeta meta;
		private final Function<T, String> format;
		private Language formattedLang;
		private Object lastFormattedVal;
		private boolean hasLastFormatted;
		private String lastFormattedStr;
		private Component lastFormattedComp;

		Config(EphemeraConfig cfg, String fieldName, Function<T, String> format) {
			this.cfg = cfg;
			this.meta = META_CACHE.computeIfAbsent(fieldName, FieldMeta::new);
			this.format = format;
		}

		boolean isIntField() {
			return meta.kind == KIND_INT;
		}

		@Override
		String id() {
			return meta.name;
		}

		@Override
		Component label() {
			return meta.label;
		}

		@Override
		String labelText() {
			return meta.labelText();
		}

		@Override
		Component description() {
			return meta.description();
		}

		@Override
		@SuppressWarnings("unchecked")
		T get() {
			return (T) meta.handle.get(cfg);
		}

		@Override
		@SuppressWarnings("unchecked")
		T valueIn(EphemeraSettingsScreen.UndoState state) {
			return (T) meta.handle.get(state.cfg());
		}

		@Override
		void set(T value) {
			meta.handle.set(cfg, value);
			if (meta.name.equals("backendVulkanMailboxUncapped")) cfg.confirmMailboxChoice();
			ConfigStore.sanitize(cfg);
		}

		@Override
		@SuppressWarnings("unchecked")
		T defaultValue() {
			return (T) meta.defaultValue;
		}

		@Override
		boolean modified() {
			return switch (meta.kind) {
				case KIND_BOOLEAN -> (boolean) meta.handle.get(cfg) != meta.defaultBool;
				case KIND_INT -> (int) meta.handle.get(cfg) != meta.defaultInt;
				case KIND_FLOAT -> Float.compare((float) meta.handle.get(cfg), meta.defaultFloat) != 0;
				case KIND_DOUBLE -> Double.compare((double) meta.handle.get(cfg), meta.defaultDouble) != 0;
				case KIND_LONG -> (long) meta.handle.get(cfg) != meta.defaultLong;
				default -> !Objects.equals(meta.handle.get(cfg), meta.defaultValue);
			};
		}

		@Override
		boolean equalsValue(Object other) {
			return switch (meta.kind) {
				case KIND_BOOLEAN -> other instanceof Boolean b && (boolean) meta.handle.get(cfg) == b;
				case KIND_INT -> other instanceof Integer i && (int) meta.handle.get(cfg) == i;
				case KIND_FLOAT -> other instanceof Float f && Float.compare((float) meta.handle.get(cfg), f) == 0;
				case KIND_DOUBLE -> other instanceof Double d && Double.compare((double) meta.handle.get(cfg), d) == 0;
				case KIND_LONG -> other instanceof Long l && (long) meta.handle.get(cfg) == l;
				default -> Objects.equals(meta.handle.get(cfg), other);
			};
		}

		@Override
		String formatText(T value) {
			Language lang = Language.getInstance();
			if (hasLastFormatted && formattedLang == lang && Objects.equals(lastFormattedVal, value)) {
				return lastFormattedStr;
			}
			String str = format.apply(value);
			formattedLang = lang;
			lastFormattedVal = value;
			hasLastFormatted = true;
			lastFormattedStr = str;
			lastFormattedComp = null;
			return str;
		}

		@Override
		Component format(T value) {
			Language lang = Language.getInstance();
			if (hasLastFormatted && formattedLang == lang && Objects.equals(lastFormattedVal, value) && lastFormattedComp != null) {
				return lastFormattedComp;
			}
			String str = formatText(value);
			lastFormattedComp = Component.literal(str);
			return lastFormattedComp;
		}
	}

	// --- vanilla option ---

	static final class Vanilla<T> extends Binding<T> {
		/** Separator left behind after the caption is cut from "Caption: value". */
		private static final String GENERIC_VALUE = "options.generic_value";
		private static final Pattern LEADING_SEPARATOR = Pattern.compile("^[\\s:\\uFF1A\\-\\u2013\\u2014]+");

		final OptionInstance<T> option;
		private final OptionInstanceAccessor<T> access;
		private final String id;
		private Language cachedCaptionLang;
		private String cachedCaptionText;

		@SuppressWarnings("unchecked")
		Vanilla(OptionInstance<T> option) {
			this.option = option;
			this.access = (OptionInstanceAccessor<T>) (Object) option;
			this.id = label().getContents() instanceof TranslatableContents caption ? caption.getKey() : option.toString();
		}

		@Override
		String id() {
			return id;
		}

		@Override
		Component label() {
			return access.ephemera$caption();
		}

		@Override
		String labelText() {
			Language lang = Language.getInstance();
			if (cachedCaptionLang != lang) {
				cachedCaptionLang = lang;
				cachedCaptionText = access.ephemera$caption().getString();
			}
			return cachedCaptionText;
		}

		@Override
		Component description() {
			if (label().getContents() instanceof TranslatableContents caption) {
				String override = "ephemera.tooltip." + caption.getKey();
				if (Language.getInstance().has(override)) return Component.translatable(override);
			}
			Tooltip tooltip = access.ephemera$tooltip().apply(get());
			return tooltip == null ? null : ((TooltipAccessor) tooltip).ephemera$message();
		}

		@Override
		T get() {
			return option.get();
		}

		@Override
		T valueIn(EphemeraSettingsScreen.UndoState state) {
			return state.valueOf(option);
		}

		@Override
		void set(T value) {
			if (option.values() instanceof OptionInstance.CycleableValueSet<T> cycle && !(option.values() instanceof OptionInstance.SliderableValueSet)) {
				cycle.valueSetter().set(option, value);
			} else {
				option.set(value);
			}
		}

		@Override
		T defaultValue() {
			return access.ephemera$initialValue();
		}

		/**
		 * Vanilla labels read "Caption: value". Takes the value argument of the generic label when
		 * there is one, otherwise cuts a leading caption, including shortened ones such as
		 * "Chunk Fade: 1.00 second(s)" for "Chunk Fade Time".
		 */
		@Override
		Component format(T value) {
			Component full = access.ephemera$toString().apply(value);
			if (full.getContents() instanceof TranslatableContents tc && tc.getKey().equals(GENERIC_VALUE) && tc.getArgs().length == 2) {
				Object arg = tc.getArgs()[1];
				return arg instanceof Component c ? c : Component.literal(String.valueOf(arg));
			}
			String text = full.getString();
			String caption = labelText();
			if (!caption.isEmpty() && text.startsWith(caption)) {
				String rest = LEADING_SEPARATOR.matcher(text.substring(caption.length())).replaceFirst("");
				if (!rest.isEmpty()) {
					return Component.literal(rest);
				}
			}
			int colon = text.indexOf(": ");
			int space = caption.indexOf(' ');
			String firstWord = space < 0 ? caption : caption.substring(0, space);
			if (colon > 0 && !firstWord.isEmpty() && text.startsWith(firstWord)) {
				return Component.literal(text.substring(colon + 2));
			}
			return full;
		}

		@Override
		boolean isVanilla() {
			return true;
		}

		/** Values a cycling control offers, or null when the option is not a fixed list. */
		List<T> choices() {
			if (option.values() instanceof OptionInstance.CycleableValueSet<T> cycle) {
				return cycle.valueListSupplier().getSelectedList();
			}
			return null;
		}
	}
}
