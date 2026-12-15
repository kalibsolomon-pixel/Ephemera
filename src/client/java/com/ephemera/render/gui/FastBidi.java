package com.ephemera.render.gui;

import com.ephemera.core.gui.FastLtrDetector;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.Arrays;
import java.util.Optional;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.FormattedCharSink;
import net.minecraft.util.StringDecomposer;

/**
 * Single-pass pure left-to-right shortcut for {@code FormattedBidiReorder.reorder}.
 *
 * <p>For text that cannot reorder under Unicode Bidi, vanilla's {@code SubStringSource.create} +
 * ICU {@code Bidi} always yields a single forward pass calling
 * {@code StringDecomposer.iterateFormatted(chunk, style, sink)} for each visited styled chunk.
 * Visiting {@code text} once into a reusable render-thread scratch collector eliminates the
 * {@code getString()} {@code StringBuilder}, {@code SubStringSource} {@code ArrayList}/
 * {@code ImmutableList}, and second {@code Component.visit} traversal, while returning a
 * {@link ValueKeyedSequence} so {@link WorldPreparedTextCache} can hit across frames even when
 * callers invoke {@code FormattedBidiReorder.reorder} on fresh {@code Component} trees each frame.
 */
public final class FastBidi {
	private static final Optional<Boolean> REJECT_SENTINEL = Optional.of(Boolean.FALSE);
	private static final Collector RENDER_COLLECTOR = new Collector();
	private static final LegacyIndexSink RENDER_LEGACY_SINK = new LegacyIndexSink();

	private FastBidi() {}

	/**
	 * Normalizes glyph indices emitted by {@link StringDecomposer#iterateFormatted} to match
	 * vanilla {@code SubStringSource}: {@code index == 0} on the first character of every style
	 * run (including immediately after leading legacy {@code §} formatting codes) and strictly
	 * positive ({@code 1, 2, ...}) for every subsequent character of the same style across chunk
	 * boundaries so {@code Font$PreparedTextBuilder} never emits 1 px underline/strikethrough
	 * overlap seams or misses a leading 1 px overhang cap.
	 */
	private static final class LegacyIndexSink implements FormattedCharSink {
		private FormattedCharSink delegate;
		private Style prevStyle;
		private int runPos;
		private boolean inUse;

		void begin(FormattedCharSink delegate) {
			this.delegate = delegate;
			this.prevStyle = null;
			this.runPos = 0;
		}

		void end() {
			this.delegate = null;
			this.prevStyle = null;
			this.runPos = 0;
		}

		@Override
		public boolean accept(int ignoredIndex, Style style, int codePoint) {
			Style prev = this.prevStyle;
			int idx;
			if (prev != null && sameFullStyle(prev, style)) {
				idx = ++this.runPos;
			} else {
				this.prevStyle = style;
				this.runPos = 0;
				idx = 0;
			}
			return this.delegate.accept(idx, style, codePoint);
		}
	}

	/**
	 * Zero-allocation equivalent of {@link StringDecomposer#iterate(String, Style, FormattedCharSink)}
	 * starting at a positive {@code indexOffset} (continuation of the same style across sibling
	 * {@code Component} chunks) so {@code Font$PreparedTextBuilder} sees {@code index > 0} and
	 * never adds a duplicate 1 px left decoration overhang between adjacent same-style siblings.
	 */
	private static boolean iterateContinuation(String text, Style style, FormattedCharSink sink) {
		int len = text.length();
		for (int i = 0; i < len; i++) {
			char c = text.charAt(i);
			if (Character.isHighSurrogate(c)) {
				if (i + 1 >= len) {
					if (!sink.accept(i + 1, style, 65533)) {
						return false;
					}
					break;
				}
				char low = text.charAt(i + 1);
				if (Character.isLowSurrogate(low)) {
					if (!sink.accept(i + 1, style, Character.toCodePoint(c, low))) {
						return false;
					}
					i++;
				} else if (!sink.accept(i + 1, style, 65533)) {
					return false;
				}
			} else if (Character.isSurrogate(c)) {
				if (!sink.accept(i + 1, style, 65533)) {
					return false;
				}
			} else if (!sink.accept(i + 1, style, c)) {
				return false;
			}
		}
		return true;
	}

	private static boolean iterateLegacySingle(String text, Style style, FormattedCharSink sink) {
		boolean reuse = RenderSystem.isOnRenderThread() && !RENDER_LEGACY_SINK.inUse;
		LegacyIndexSink wrapper = reuse ? RENDER_LEGACY_SINK : new LegacyIndexSink();
		if (reuse) {
			wrapper.inUse = true;
		}
		wrapper.begin(sink);
		try {
			return StringDecomposer.iterateFormatted(text, style, wrapper);
		} finally {
			wrapper.end();
			if (reuse) {
				wrapper.inUse = false;
			}
		}
	}

	private static boolean iterateLegacyMulti(String[] texts, Style[] styles, FormattedCharSink sink) {
		boolean reuse = RenderSystem.isOnRenderThread() && !RENDER_LEGACY_SINK.inUse;
		LegacyIndexSink wrapper = reuse ? RENDER_LEGACY_SINK : new LegacyIndexSink();
		if (reuse) {
			wrapper.inUse = true;
		}
		wrapper.begin(sink);
		try {
			for (int i = 0; i < texts.length; i++) {
				if (!StringDecomposer.iterateFormatted(texts[i], styles[i], wrapper)) {
					return false;
				}
			}
			return true;
		} finally {
			wrapper.end();
			if (reuse) {
				wrapper.inUse = false;
			}
		}
	}

	/**
	 * Immutable LTR {@link FormattedCharSequence} carrying a precomputed zero-allocation visual
	 * content hash so {@link WorldPreparedTextCache} can match by value across freshly reordered
	 * sequences.
	 */
	public interface ValueKeyedSequence extends FormattedCharSequence {
		int valueHash();

		boolean sameContent(ValueKeyedSequence other);
	}

	/** @return the reordered sequence, or null when the text needs the full bidi algorithm */
	public static FormattedCharSequence tryReorder(FormattedText text, boolean defaultRtl) {
		if (text == null) {
			return null;
		}
		boolean reuse = RenderSystem.isOnRenderThread() && !RENDER_COLLECTOR.inUse;
		Collector collector = reuse ? RENDER_COLLECTOR : new Collector();
		if (reuse) {
			collector.inUse = true;
		}
		try {
			collector.reset(defaultRtl);
			text.visit(collector, Style.EMPTY);
			if (collector.rejected) {
				return null;
			}
			int count = collector.count;
			if (count == 0) {
				return FormattedCharSequence.EMPTY;
			}
			if (!collector.strongLtr) {
				return null;
			}
			if (count == 1) {
				return new SingleLtrRun(collector.texts[0], collector.styles[0], collector.hasLegacySection);
			}
			return new MultiLtrRuns(
				Arrays.copyOf(collector.texts, count),
				Arrays.copyOf(collector.styles, count),
				collector.hasLegacySection
			);
		} finally {
			if (reuse) {
				collector.clearRefs();
				collector.inUse = false;
			}
		}
	}

	private static final class Collector implements FormattedText.StyledContentConsumer<Boolean> {
		String[] texts = new String[16];
		Style[] styles = new Style[16];
		int count;
		boolean strongLtr;
		boolean hasLegacySection;
		boolean rejected;
		boolean inUse;

		void reset(boolean defaultRtl) {
			count = 0;
			strongLtr = !defaultRtl;
			hasLegacySection = false;
			rejected = false;
		}

		void clearRefs() {
			for (int i = 0; i < count; i++) {
				texts[i] = null;
				styles[i] = null;
			}
			count = 0;
		}

		@Override
		public Optional<Boolean> accept(Style style, String chunk) {
			if (chunk.isEmpty()) {
				return Optional.empty();
			}
			int kind = FastLtrDetector.classifyChunk(chunk, true);
			if (kind == FastLtrDetector.CHUNK_REJECT) {
				rejected = true;
				return REJECT_SENTINEL;
			}
			if ((kind & FastLtrDetector.CHUNK_STRONG_LTR) != 0) {
				strongLtr = true;
			}
			if ((kind & FastLtrDetector.FLAG_HAS_LEGACY_SECTION) != 0) {
				hasLegacySection = true;
			}
			int idx = count;
			if (idx == texts.length) {
				int next = idx * 2;
				texts = Arrays.copyOf(texts, next);
				styles = Arrays.copyOf(styles, next);
			}
			texts[idx] = chunk;
			styles[idx] = style;
			count = idx + 1;
			return Optional.empty();
		}
	}

	private static final class SingleLtrRun implements ValueKeyedSequence {
		private final String text;
		private final Style style;
		private final boolean hasLegacySection;
		private final int hash;

		SingleLtrRun(String text, Style style, boolean hasLegacySection) {
			this.text = text;
			this.style = style;
			this.hasLegacySection = hasLegacySection;
			int h = 31 * text.hashCode() + styleFullHash(style);
			this.hash = 31 * h + (hasLegacySection ? 1 : 0);
		}

		@Override
		public boolean accept(FormattedCharSink sink) {
			return hasLegacySection
				? iterateLegacySingle(text, style, sink)
				: StringDecomposer.iterate(text, style, sink);
		}

		@Override
		public int valueHash() {
			return hash;
		}

		@Override
		public boolean sameContent(ValueKeyedSequence other) {
			if (this == other) {
				return true;
			}
			if (!(other instanceof SingleLtrRun o)) {
				return false;
			}
			return this.hash == o.hash
				&& this.hasLegacySection == o.hasLegacySection
				&& this.text.equals(o.text)
				&& sameFullStyle(this.style, o.style);
		}
	}

	private static final class MultiLtrRuns implements ValueKeyedSequence {
		private final String[] texts;
		private final Style[] styles;
		private final boolean hasLegacySection;
		private final int hash;

		MultiLtrRuns(String[] texts, Style[] styles, boolean hasLegacySection) {
			this.texts = texts;
			this.styles = styles;
			this.hasLegacySection = hasLegacySection;
			int h = hasLegacySection ? 37 : 17;
			for (int i = 0; i < texts.length; i++) {
				h = 31 * h + texts[i].hashCode();
				h = 31 * h + styleFullHash(styles[i]);
			}
			this.hash = h;
		}

		@Override
		public boolean accept(FormattedCharSink sink) {
			String[] texts = this.texts;
			Style[] styles = this.styles;
			if (this.hasLegacySection) {
				return iterateLegacyMulti(texts, styles, sink);
			}
			for (int i = 0; i < texts.length; i++) {
				boolean sameAsPrev = i > 0 && sameFullStyle(styles[i], styles[i - 1]);
				boolean ok = sameAsPrev
					? iterateContinuation(texts[i], styles[i], sink)
					: StringDecomposer.iterate(texts[i], styles[i], sink);
				if (!ok) {
					return false;
				}
			}
			return true;
		}

		@Override
		public int valueHash() {
			return hash;
		}

		@Override
		public boolean sameContent(ValueKeyedSequence other) {
			if (this == other) {
				return true;
			}
			if (!(other instanceof MultiLtrRuns o)) {
				return false;
			}
			if (this.hash != o.hash
				|| this.hasLegacySection != o.hasLegacySection
				|| this.texts.length != o.texts.length) {
				return false;
			}
			for (int i = 0; i < this.texts.length; i++) {
				if (!this.texts[i].equals(o.texts[i]) || !sameFullStyle(this.styles[i], o.styles[i])) {
					return false;
				}
			}
			return true;
		}
	}

	/**
	 * Zero-allocation full hash for {@link Style} (avoids vanilla {@code Style.hashCode()}'s
	 * {@code Objects.hash} {@code Object[10]} varargs allocation while including interactive
	 * {@link ClickEvent}, {@link HoverEvent}, and insertion fields so {@link WorldPreparedTextCache}
	 * never aliases chat/book links with identical visible text).
	 */
	private static int styleFullHash(Style s) {
		if (s == Style.EMPTY) {
			return 0;
		}
		TextColor color = s.getColor();
		Integer shadow = s.getShadowColor();
		int flags = (s.isBold() ? 1 : 0)
			| (s.isItalic() ? 2 : 0)
			| (s.isUnderlined() ? 4 : 0)
			| (s.isStrikethrough() ? 8 : 0)
			| (s.isObfuscated() ? 16 : 0);
		int h = color != null ? color.getValue() : -1;
		h = 31 * h + (shadow != null ? shadow : 0);
		h = 31 * h + flags;
		FontDescription font = s.getFont();
		if (font != FontDescription.DEFAULT) {
			h = 31 * h + font.hashCode();
		}
		ClickEvent click = s.getClickEvent();
		if (click != null) {
			h = 31 * h + click.hashCode();
		}
		HoverEvent hover = s.getHoverEvent();
		if (hover != null) {
			h = 31 * h + hover.hashCode();
		}
		String insertion = s.getInsertion();
		if (insertion != null) {
			h = 31 * h + insertion.hashCode();
		}
		return h;
	}

	private static boolean sameFullStyle(Style a, Style b) {
		if (a == b) {
			return true;
		}
		if (a.isBold() != b.isBold()
			|| a.isItalic() != b.isItalic()
			|| a.isUnderlined() != b.isUnderlined()
			|| a.isStrikethrough() != b.isStrikethrough()
			|| a.isObfuscated() != b.isObfuscated()) {
			return false;
		}
		TextColor ca = a.getColor();
		TextColor cb = b.getColor();
		if (ca != cb && (ca == null || cb == null || ca.getValue() != cb.getValue())) {
			return false;
		}
		Integer sa = a.getShadowColor();
		Integer sb = b.getShadowColor();
		if (sa != sb && (sa == null || sb == null || sa.intValue() != sb.intValue())) {
			return false;
		}
		FontDescription fa = a.getFont();
		FontDescription fb = b.getFont();
		if (fa != fb && !fa.equals(fb)) {
			return false;
		}
		ClickEvent cla = a.getClickEvent();
		ClickEvent clb = b.getClickEvent();
		if (cla != clb && (cla == null || clb == null || !cla.equals(clb))) {
			return false;
		}
		HoverEvent hva = a.getHoverEvent();
		HoverEvent hvb = b.getHoverEvent();
		if (hva != hvb && (hva == null || hvb == null || !hva.equals(hvb))) {
			return false;
		}
		String ia = a.getInsertion();
		String ib = b.getInsertion();
		return ia == ib || (ia != null && ia.equals(ib));
	}
}
