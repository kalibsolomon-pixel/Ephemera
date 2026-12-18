package com.ephemera.render.culling;

import net.minecraft.network.chat.FormattedText;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DisplayTextBoundsTest {
	@Test
	void componentsShareLineWidthAndChangingTextReplacesThePreviousBounds() {
		var bounds = new DisplayTextBounds();
		var text = FormattedText.composite(FormattedText.of("123"), FormattedText.of("4567\n"),
			FormattedText.of("\nab\n"));
		// Four lines including the trailing empty one, plus two wraps on the first.
		assertEquals(Math.hypot(0.75, 6 * .25 + .35), bounds.reach(text, 27, 1));
		assertEquals(Math.hypot(.75, .75), bounds.reach(FormattedText.EMPTY, 0, 1));
		assertEquals(Math.hypot((63 * .0125 + .25) * 2, (4 * .25 + .35) * 2), bounds.reach(text, 100, 2));
	}
}
