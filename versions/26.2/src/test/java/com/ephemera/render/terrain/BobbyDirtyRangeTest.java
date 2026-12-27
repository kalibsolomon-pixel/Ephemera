package com.ephemera.render.terrain;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BobbyDirtyRangeTest {
	@Test
	void allSectionsKeepTheirFirstVisitOrderWithoutRepeatedWrites() {
		for (int min : new int[]{-64, -4, 0, 8}) {
			for (int height : new int[]{0, 1, 2, 16, 23, 24, 256}) {
				var expected = new LinkedHashSet<Integer>();
				var actual = new ArrayList<Integer>();
				for (int y = min; y < min + height; y++) {
					for (int col = 0; col < 9; col++) {
						for (int j = y - 1; j <= y + 1; j++) expected.add(1024 * col + j);
						for (int j = BobbyDirtyRange.firstY(min, y); j <= y + 1; j++) actual.add(1024 * col + j);
					}
				}
				assertEquals(new ArrayList<>(expected), actual);
			}
		}
	}
}
