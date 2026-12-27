package com.ephemera.render.instancing;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class InstancedModelsTest {
	private static final class Counted extends ArrayList<Integer> {
		int writes;
		@Override public Integer set(int i, Integer value) {
			writes++;
			return super.set(i, value);
		}
	}

	@Test void leavesCpuOnlyGroupsUntouchedAndCompactsOnlyTheMixedTail() throws Exception {
		var seen = InstancedModels.class.getDeclaredField("seen");
		var taken = InstancedModels.class.getDeclaredField("TAKEN");
		var remove = InstancedModels.class.getDeclaredMethod("removeTaken", List.class);
		seen.setAccessible(true);
		taken.setAccessible(true);
		remove.setAccessible(true);
		BitSet mask = (BitSet) taken.get(null);
		try {
			Counted first = new Counted(), second = new Counted();
			for (int i = 0; i < 128; i++) first.add(i);
			second.addAll(List.of(0, 1, 2, 3, 4, 5));
			mask.set(130);
			mask.set(132);
			remove.invoke(null, first);
			remove.invoke(null, second);
			assertEquals(134, seen.getInt(null));
			assertEquals(List.of(0, 1, 3, 5), second);
			assertEquals(0, first.writes);
			assertEquals(2, second.writes);

			// Keep the cumulative bit offset across empty, all-GPU, mixed and CPU-only
			// groups, including submissions on either side of a 64-bit word boundary.
			var random = new java.util.Random(12111);
			int offset = 134;
			for (int group = 0; group < 128; group++) {
				int count = random.nextInt(140);
				var input = new ArrayList<Integer>();
				var expected = new ArrayList<Integer>();
				for (int i = 0; i < count; i++) {
					input.add(i);
					if (group % 3 == 0 || group % 3 == 1 && random.nextBoolean()) mask.set(offset + i);
					else expected.add(i);
				}
				remove.invoke(null, input);
				offset += count;
				assertEquals(offset, seen.getInt(null));
				assertEquals(expected, input);
				remove.invoke(null, new ArrayList<>());
				assertEquals(offset, seen.getInt(null));
			}
		} finally {
			seen.setInt(null, 0);
			mask.clear();
		}
	}
}
