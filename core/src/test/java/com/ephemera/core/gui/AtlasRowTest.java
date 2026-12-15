package com.ephemera.core.gui;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AtlasRowTest {
	@Test
	void adjacentGlintUpdatesShareOneDrawWithoutClearingGapsOrCrossingRows() {
		var calls = new ArrayList<String>();
		var row = new AtlasRow<String>((x, y, batch) -> {
			StringBuilder icons = new StringBuilder();
			for (int i = 0; i < batch.width(); i++) icons.append(batch.item(i));
			calls.add(x + "," + y + "=" + icons);
		});
		row.add(0, 0, "a");
		row.add(1, 0, "b");
		row.add(2, 0, "c");
		row.add(4, 0, "e");
		row.add(5, 1, "f");
		row.add(5, 1, "g");
		row.flush();
		row.flush();
		assertEquals(List.of("0,0=abc", "4,0=e", "5,1=f", "5,1=g"), calls);
		assertEquals(1, row.width());
	}

	@Test
	void longRunsSplitAtCapacityAndFailedDrawsReleaseTheRow() {
		var widths = new ArrayList<Integer>();
		var row = new AtlasRow<Integer>((x, y, batch) -> {
			if (y == 1) throw new IllegalStateException("interrupted pass");
			widths.add(batch.width());
			for (int i = 0; i < batch.width(); i++) assertEquals(x + i, batch.item(i));
		});
		row.add(1, 1, 1);
		row.add(2, 1, 2);
		assertThrows(IllegalStateException.class, row::flush);
		assertNull(row.item(0));
		assertNull(row.item(1));
		for (int i = 0; i < 12; i++) row.add(i, 2, i);
		row.flush();
		assertEquals(List.of(8, 4), widths);
	}

	@Test
	void invalidBoundsAndIconsRequiringClippingStaySeparate() {
		assertTrue(AtlasRow.fits(-0.5, -0.5, 0.5, 0.5));
		assertFalse(AtlasRow.fits(-0.51, 0, 0.5, 0.25));
		assertFalse(AtlasRow.fits(0, 0, 0.51, 0.25));
		assertFalse(AtlasRow.fits(0, 0, 0, 0));
		assertFalse(AtlasRow.fits(Double.NaN, 0, 0, 0.25));
	}

	@Test
	void customCapacityAndIsEmptyTrackQueuedState() {
		var widths = new ArrayList<Integer>();
		var row = new AtlasRow<Integer>(16, (x, y, batch) -> widths.add(batch.width()));
		assertTrue(row.isEmpty());
		assertEquals(1, row.width());
		for (int i = 0; i < 20; i++) {
			row.add(i, 0, i);
			assertFalse(row.isEmpty());
		}
		row.flush();
		assertTrue(row.isEmpty());
		assertEquals(List.of(16, 4), widths);
	}
}
