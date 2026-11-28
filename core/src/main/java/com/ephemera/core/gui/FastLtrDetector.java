package com.ephemera.core.gui;

/**
 * Conservative check that a string cannot be changed by the Unicode bidirectional algorithm, so the
 * ICU {@code Bidi} pass can be skipped and the text emitted as a single left-to-right run.
 * <p>
 * Accepted: strong left-to-right letters plus weak/neutral characters (European digits, separators,
 * terminators, whitespace, other neutrals, nonspacing marks, boundary neutrals). With every
 * character at embedding level 0 the visual order equals the logical order.
 * Rejected (falls back to the full algorithm): right-to-left and Arabic letters, Arabic-Indic digits,
 * all explicit embedding/override/isolate controls, paragraph and segment separators (so multi-paragraph
 * text is never judged), and unassigned code points.
 * <p>
 * With a default-RTL paragraph direction the paragraph level comes from the first strong character, so
 * the text must also contain at least one strong left-to-right character to stay at level 0.
 */
public final class FastLtrDetector {
	public static final int CHUNK_REJECT = 0;
	public static final int CHUNK_NEUTRAL = 1;
	public static final int CHUNK_STRONG_LTR = 2;
	/** Bit OR'd into {@link #CHUNK_NEUTRAL} or {@link #CHUNK_STRONG_LTR} when the chunk contains {@code '§'}. */
	public static final int FLAG_HAS_LEGACY_SECTION = 4;

	private static final byte REJECT = 0;
	private static final byte NEUTRAL = 1;
	private static final byte STRONG_LTR = 2;

	private static final byte[] ASCII = new byte[128];

	static {
		for (int c = 0x20; c < 0x7F; c++) {
			ASCII[c] = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') ? STRONG_LTR : NEUTRAL;
		}
	}

	private FastLtrDetector() {}

	/**
	 * Classifies a single styled chunk in one linear pass without concatenating sibling chunks.
	 *
	 * @param skipLegacySectionCodes when true, valid {@code §<char>} legacy formatting pairs are
	 *     ignored for bidi classification (matching {@code StringDecomposer.iterateFormatted}
	 *     stripping them before ICU {@code Bidi} sees the plain string) and
	 *     {@link #FLAG_HAS_LEGACY_SECTION} is set in the returned bitmask
	 * @return {@link #CHUNK_REJECT} if the chunk requires the full bidi algorithm, otherwise
	 *     {@link #CHUNK_NEUTRAL} or {@link #CHUNK_STRONG_LTR} optionally OR'd with
	 *     {@link #FLAG_HAS_LEGACY_SECTION}
	 */
	public static int classifyChunk(CharSequence text, boolean skipLegacySectionCodes) {
		boolean strongLtr = false;
		boolean hasLegacySection = false;
		int length = text.length();
		for (int i = 0; i < length; i++) {
			char c = text.charAt(i);
			if (c < 128) {
				byte kind = ASCII[c];
				if (kind == REJECT) {
					return CHUNK_REJECT;
				}
				if (kind == STRONG_LTR) {
					strongLtr = true;
				}
				continue;
			}
			if (skipLegacySectionCodes && c == '\u00A7') {
				if (i + 1 >= length) {
					return CHUNK_REJECT;
				}
				char next = text.charAt(++i);
				if (Character.isSurrogate(next)) {
					return CHUNK_REJECT;
				}
				hasLegacySection = true;
				continue;
			}
			int codePoint = c;
			if (Character.isHighSurrogate(c)) {
				if (i + 1 >= length || !Character.isLowSurrogate(text.charAt(i + 1))) {
					return CHUNK_REJECT;
				}
				codePoint = Character.toCodePoint(c, text.charAt(++i));
			} else if (Character.isLowSurrogate(c)) {
				return CHUNK_REJECT;
			}
			switch (Character.getDirectionality(codePoint)) {
				case Character.DIRECTIONALITY_LEFT_TO_RIGHT -> strongLtr = true;
				case Character.DIRECTIONALITY_EUROPEAN_NUMBER,
					Character.DIRECTIONALITY_EUROPEAN_NUMBER_SEPARATOR,
					Character.DIRECTIONALITY_EUROPEAN_NUMBER_TERMINATOR,
					Character.DIRECTIONALITY_COMMON_NUMBER_SEPARATOR,
					Character.DIRECTIONALITY_WHITESPACE,
					Character.DIRECTIONALITY_OTHER_NEUTRALS,
					Character.DIRECTIONALITY_NONSPACING_MARK,
					Character.DIRECTIONALITY_BOUNDARY_NEUTRAL -> {
				}
				default -> {
					return CHUNK_REJECT;
				}
			}
		}
		int result = strongLtr ? CHUNK_STRONG_LTR : CHUNK_NEUTRAL;
		return hasLegacySection ? (result | FLAG_HAS_LEGACY_SECTION) : result;
	}

	/**
	 * @param defaultRtl true when the paragraph direction is "default right-to-left" (first strong character decides)
	 * @return true only if the string is guaranteed to reorder to itself under the bidi algorithm
	 */
	public static boolean isPureLtr(CharSequence text, boolean defaultRtl) {
		int kind = classifyChunk(text, false);
		if (kind == CHUNK_REJECT) {
			return false;
		}
		return !defaultRtl || (kind & CHUNK_STRONG_LTR) != 0;
	}
}
