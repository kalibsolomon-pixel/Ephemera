package com.ephemera.render.gui;

import com.ephemera.core.gui.WorldTextCachePolicy;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.Arrays;
import net.minecraft.client.gui.Font;
import net.minecraft.util.FormattedCharSequence;

/**
 * Zero-allocation 2-way set-associative render-thread cache for world-space and GUI
 * {@link Font.PreparedText} instances (entity nametags, {@code TextDisplay} holograms, signs,
 * scoreboards, lore tooltips, tab lists, and chat).
 *
 * <p>2-way associativity eliminates birthday-paradox self-eviction when 100-300 text lines
 * (multiplayer hub holograms + 15-line scoreboard + 80-player tab list + multi-line PvP tooltips)
 * are drawn on the same frame, avoiding repeated {@code Font.prepareText} and glyph allocation churn.
 */
public final class WorldPreparedTextCache {
	private static final int SETS = WorldTextCachePolicy.SLOT_COUNT;
	private static final int SLOTS = SETS * 2;
	// Normal text uses bits 0 and 1 for drop shadow and empty glyphs.
	private static final int OUTLINE = 4;

	private static final long[] FINGERPRINTS = new long[SLOTS];
	private static final Font[] FONTS = new Font[SLOTS];
	private static final FormattedCharSequence[] SEQS = new FormattedCharSequence[SLOTS];
	private static final int[] X_BITS = new int[SLOTS];
	private static final int[] Y_BITS = new int[SLOTS];
	private static final int[] COLORS = new int[SLOTS];
	private static final int[] BG_COLORS = new int[SLOTS];
	private static final byte[] FLAGS = new byte[SLOTS];
	private static final long[] ENTRY_GEN = new long[SLOTS];
	private static final long[] ENTRY_FRAME = new long[SLOTS];
	private static final Font.PreparedText[] PREPARED = new Font.PreparedText[SLOTS];
	private static final byte[] VICTIM = new byte[SETS];

	private static long generation = 1L;
	private static long frameCounter = 1L;
	private static boolean deferred;

	private WorldPreparedTextCache() {}

	public static Font.PreparedText lookupOutline(Font font, FormattedCharSequence seq, float x, float y, int color) {
		return lookup(font, seq, x, y, color, OUTLINE, 0);
	}

	public static void storeOutline(Font font, FormattedCharSequence seq, float x, float y, int color,
			Font.PreparedText prepared) {
		store(font, seq, x, y, color, OUTLINE, 0, prepared);
	}

	public static void beginFrame() {
		frameCounter++;
		deferred = false;
	}

	/** Render thread only. A provider emitted a temporary glyph during text preparation.
	 * Keep completed entries readable and retry new text after the next frame starts. */
	public static void deferWrites() {
		deferred = true;
	}

	public static boolean isDeferred() {
		return deferred;
	}

	/** Changes when glyphs prepared earlier must not be drawn again. */
	public static long generation() {
		return generation;
	}

	/** Clears all cached glyph lists on resource reload, font reload, or world switch. */
	public static void invalidate() {
		generation++;
		Arrays.fill(FONTS, null);
		Arrays.fill(SEQS, null);
		Arrays.fill(PREPARED, null);
		NameTagDisplayCache.invalidateWidths();
	}

	private static int sequenceHash(FormattedCharSequence seq) {
		return seq instanceof FastBidi.ValueKeyedSequence keyed
			? keyed.valueHash()
			: System.identityHashCode(seq);
	}

	static boolean matchesSequence(FormattedCharSequence cached, FormattedCharSequence query) {
		if (cached == query) {
			return true;
		}
		if (cached instanceof FastBidi.ValueKeyedSequence a && query instanceof FastBidi.ValueKeyedSequence b) {
			return a.sameContent(b);
		}
		return false;
	}

	private static boolean matchesSlot(
		int slot, long fingerprint, Font font, FormattedCharSequence seq,
		int xBits, int yBits, int color, int backgroundColor, byte flags
	) {
		return FINGERPRINTS[slot] == fingerprint
			&& ENTRY_GEN[slot] == generation
			&& FONTS[slot] == font
			&& X_BITS[slot] == xBits
			&& Y_BITS[slot] == yBits
			&& COLORS[slot] == color
			&& BG_COLORS[slot] == backgroundColor
			&& FLAGS[slot] == flags
			&& WorldTextCachePolicy.isFresh(frameCounter, ENTRY_FRAME[slot])
			&& matchesSequence(SEQS[slot], seq);
	}

	public static Font.PreparedText lookup(
		Font font,
		FormattedCharSequence seq,
		float x,
		float y,
		int color,
		boolean dropShadow,
		boolean includeEmpty,
		int backgroundColor
	) {
		return lookup(font, seq, x, y, color, WorldTextCachePolicy.packFlags(dropShadow, includeEmpty), backgroundColor);
	}

	private static Font.PreparedText lookup(Font font, FormattedCharSequence seq, float x, float y,
			int color, int flags, int backgroundColor) {
		if (font == null || seq == null || !GuiFeatures.get().fastLtrText || !RenderSystem.isOnRenderThread()) {
			return null;
		}
		int xBits = Float.floatToRawIntBits(x);
		int yBits = Float.floatToRawIntBits(y);
		byte flagsByte = (byte) flags;
		long fingerprint = WorldTextCachePolicy.fingerprint(sequenceHash(seq), xBits, yBits, color, backgroundColor, flags);
		int set = (int) fingerprint & WorldTextCachePolicy.SLOT_MASK;
		int slot = find(set, fingerprint, font, seq, xBits, yBits, color, backgroundColor, flagsByte);
		if (slot < 0) return null;
		ENTRY_FRAME[slot] = frameCounter;
		VICTIM[set] = (byte) ((slot ^ 1) & 1);
		return PREPARED[slot];
	}

	private static int find(int set, long fingerprint, Font font, FormattedCharSequence seq,
			int xBits, int yBits, int color, int backgroundColor, byte flags) {
		int mru = (set << 1) | ((VICTIM[set] ^ 1) & 1);
		if (matchesSlot(mru, fingerprint, font, seq, xBits, yBits, color, backgroundColor, flags)) return mru;
		return matchesSlot(mru ^ 1, fingerprint, font, seq, xBits, yBits, color, backgroundColor, flags) ? mru ^ 1 : -1;
	}

	public static void store(
		Font font,
		FormattedCharSequence seq,
		float x,
		float y,
		int color,
		boolean dropShadow,
		boolean includeEmpty,
		int backgroundColor,
		Font.PreparedText prepared
	) {
		store(font, seq, x, y, color, WorldTextCachePolicy.packFlags(dropShadow, includeEmpty), backgroundColor, prepared);
	}

	private static void store(Font font, FormattedCharSequence seq, float x, float y,
			int color, int flags, int backgroundColor, Font.PreparedText prepared) {
		if (deferred || font == null || seq == null || prepared == null
			|| !GuiFeatures.get().fastLtrText
			|| !RenderSystem.isOnRenderThread()
			|| !(prepared instanceof PreparedTextCacheable cacheable)
			|| !cacheable.ephemera$isCacheable()) {
			return;
		}
		int xBits = Float.floatToRawIntBits(x);
		int yBits = Float.floatToRawIntBits(y);
		byte flagsByte = (byte) flags;
		long fingerprint = WorldTextCachePolicy.fingerprint(sequenceHash(seq), xBits, yBits, color, backgroundColor, flags);
		int set = (int) fingerprint & WorldTextCachePolicy.SLOT_MASK;
		int slot = find(set, fingerprint, font, seq, xBits, yBits, color, backgroundColor, flagsByte);
		if (slot < 0) slot = (set << 1) | (VICTIM[set] & 1);
		VICTIM[set] = (byte) ((slot ^ 1) & 1);
		FINGERPRINTS[slot] = fingerprint;
		FONTS[slot] = font;
		SEQS[slot] = seq;
		X_BITS[slot] = xBits;
		Y_BITS[slot] = yBits;
		COLORS[slot] = color;
		BG_COLORS[slot] = backgroundColor;
		FLAGS[slot] = flagsByte;
		ENTRY_GEN[slot] = generation;
		ENTRY_FRAME[slot] = frameCounter;
		PREPARED[slot] = prepared;
	}
}
