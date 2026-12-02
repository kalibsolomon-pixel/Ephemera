package com.ephemera.engine.text;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import net.minecraft.ChatFormatting;
import org.junit.jupiter.api.Test;

class ChatFormattingLookupTest {
	@Test
	void matchesVanillaGetByCodeForAllCharacters() {
		for (ChatFormatting fmt : ChatFormatting.values()) {
			char code = fmt.toString().charAt(1);
			assertEquals(fmt, ChatFormattingLookup.getByCode(code));
			assertEquals(fmt, ChatFormattingLookup.getByCode(Character.toUpperCase(code)));
			assertEquals(fmt, ChatFormattingLookup.getByCode(Character.toLowerCase(code)));
		}
		for (char c = 0; c < 256; c++) {
			ChatFormatting expected = ChatFormatting.getByCode(c);
			assertEquals(expected, ChatFormattingLookup.getByCode(c), "code=" + (int) c);
		}
		assertNull(ChatFormattingLookup.getByCode('\u00A7'));
		assertNull(ChatFormattingLookup.getByCode('\u2603'));
	}
}
