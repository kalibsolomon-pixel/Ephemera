package com.ephemera.engine.text;

import net.minecraft.ChatFormatting;

/**
 * O(1) zero-allocation lookup table for {@link ChatFormatting#getByCode(char)}, eliminating the
 * per-call {@code ChatFormatting.values()} array clone on legacy {@code §} formatting codes.
 */
public final class ChatFormattingLookup {
	private static final ChatFormatting[] VALUES = ChatFormatting.values();
	private static final ChatFormatting[] BY_ASCII = buildAsciiTable();

	private ChatFormattingLookup() {}

	private static char codeOf(ChatFormatting fmt) {
		return fmt.toString().charAt(1);
	}

	private static ChatFormatting[] buildAsciiTable() {
		ChatFormatting[] table = new ChatFormatting[128];
		for (ChatFormatting fmt : VALUES) {
			char code = codeOf(fmt);
			char lower = Character.toLowerCase(code);
			char upper = Character.toUpperCase(code);
			if (lower < 128 && table[lower] == null) {
				table[lower] = fmt;
			}
			if (upper < 128 && table[upper] == null) {
				table[upper] = fmt;
			}
		}
		return table;
	}

	public static ChatFormatting getByCode(char code) {
		if (code < 128) {
			return BY_ASCII[code];
		}
		char lower = Character.toLowerCase(code);
		for (ChatFormatting fmt : VALUES) {
			if (codeOf(fmt) == lower) {
				return fmt;
			}
		}
		return null;
	}
}
