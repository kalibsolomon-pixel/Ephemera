package com.ephemera.core.gui;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SidebarTopEntriesTest {
	private record Score(String name, int value, boolean hidden) {}
	private static final Comparator<Score> ORDER = Comparator.comparingInt(Score::value).reversed()
		.thenComparing(Score::name, String.CASE_INSENSITIVE_ORDER);

	@Test
	void stableIncludingCutoffTiesHiddenRowsAndCaseVariants() {
		Random random = new Random(321);
		Score[] top = new Score[15];
		for (int count : new int[] {0, 1, 15, 16, 100, 1000}) {
			for (int pass = 0; pass < 50; pass++) {
				var entries = new ArrayList<Score>();
				for (int i = 0; i < count; i++) {
					String name = i % 2 == 0 ? "Alpha" : "ALPHA";
					if (pass > 2) name += random.nextInt(6);
					entries.add(new Score(name, pass < 3 ? -5 : random.nextInt(11) - 5,
						pass == 1 || pass > 1 && random.nextInt(5) == 0));
				}
				var expected = entries.stream().filter(e -> !e.hidden()).sorted(ORDER).limit(15).toList();
				int n = SidebarTopEntries.select(entries, e -> !e.hidden(), ORDER, top);
				assertEquals(expected, Arrays.asList(top).subList(0, n));
				for (int i = 0; i < n; i++) assertSame(expected.get(i), top[i]);
			}
		}
	}
}
