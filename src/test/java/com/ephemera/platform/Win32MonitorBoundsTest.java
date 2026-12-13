package com.ephemera.platform;

import org.junit.jupiter.api.Test;

import static com.ephemera.platform.Win32DisplayRuntime.containsWindow;
import static org.junit.jupiter.api.Assertions.*;

class Win32MonitorBoundsTest {
	@Test
	void acceptsExactBorderlessAndInsetWindowsInDesktopCoordinates() {
		assertTrue(containsWindow(0, 0, 2560, 1440, 0, 0, 2560, 1440));
		assertTrue(containsWindow(-1920, -100, 1920, 1080, -1720, 0, 1600, 900));
	}

	@Test
	void leavesSecondarySpanningAndEmptyWindowsToMinecraft() {
		assertFalse(containsWindow(0, 0, 2560, 1440, 2560, 0, 1920, 1080));
		assertFalse(containsWindow(0, 0, 2560, 1440, -1, 0, 2560, 1440));
		assertFalse(containsWindow(0, 0, 2560, 1440, 0, 0, 2560, 1441));
		assertFalse(containsWindow(0, 0, 2560, 1440, 0, 0, 0, 0));
		assertFalse(containsWindow(0, 0, 2560, 1440, Integer.MAX_VALUE, 0, 1000, 800));
	}
}
