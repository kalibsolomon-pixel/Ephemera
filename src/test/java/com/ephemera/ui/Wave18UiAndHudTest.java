package com.ephemera.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class Wave18UiAndHudTest {
	@Test
	void keyboardNavigationKeepsTooltipPriorityOverStationaryCursor() {
		String hovered = "row-hovered";
		String focused = "row-focused";

		// Keyboard navigation active: focused row wins even if the stationary mouse sits on another row.
		assertSame(focused, EphemeraSettingsScreen.selectDescribedRow(hovered, focused, true));
		// Once the mouse moves (keyboardActive == false), hover regains priority.
		assertSame(hovered, EphemeraSettingsScreen.selectDescribedRow(hovered, focused, false));
		// Fallbacks when either side is absent.
		assertSame(hovered, EphemeraSettingsScreen.selectDescribedRow(hovered, null, true));
		assertSame(focused, EphemeraSettingsScreen.selectDescribedRow(null, focused, false));
		assertNull(EphemeraSettingsScreen.selectDescribedRow(null, null, false));
	}
}
