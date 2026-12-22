package com.ephemera.mixin.common.worldgen;

import com.google.common.collect.ImmutableList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class WorldgenAllocationTest {
	@Test
	void rectangularNoiseSlicesHaveIndependentRowsAndCells() throws Exception {
		var method = NoiseSliceMixin.class.getDeclaredMethod("allocateSlice", int.class, int.class);
		method.setAccessible(true);
		var interpolator = new NoiseSliceMixin() {};
		for (int height : new int[] {0, 1, 48, 64}) {
			var slice = (double[][]) method.invoke(interpolator, height, 4);
			assertEquals(5, slice.length);
			for (double[] row : slice) {
				assertArrayEquals(new double[height + 1], row);
				row[0] = 1.0;
			}
		}
	}

	@Test
	void sequenceBuildersAreDistinctAcrossContextsAndKeepInputOrder() throws Exception {
		var field = SurfaceRuleBuilderMixin.class.getDeclaredField("sequence");
		field.setAccessible(true);
		var helper = new SurfaceRuleBuilderMixin() {};
		field.set(helper, List.of(1, 2, 3));
		var method = SurfaceRuleBuilderMixin.class.getDeclaredMethod("ephemera$sizedRules");
		method.setAccessible(true);
		@SuppressWarnings("unchecked")
		var builder = (ImmutableList.Builder<Integer>) method.invoke(helper);
		assertEquals(List.of(3, 2, 1), builder.add(3, 2, 1).build());
		assertTrue(((ImmutableList.Builder<?>) method.invoke(helper)).build().isEmpty());
	}
}
