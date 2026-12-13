package com.ephemera.mixin.client.fastwrite;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ChestLidTest {
	@Test
	void cachesOnlyTheTwoRestingAnglesAndPreservesEveryBit() throws Exception {
		var mixin = new ChestLidMixin() {};
		var box = ChestLidMixin.class.getDeclaredMethod("ephemera$lidAngle", float.class);
		box.setAccessible(true);
		for (float lid : new float[]{0f, 1f, -0f, Float.MIN_VALUE, 0.37f, 0.99f, Float.NaN}) {
			Float result = (Float) box.invoke(mixin, lid);
			assertEquals(Float.floatToRawIntBits(lid), Float.floatToRawIntBits(result));
			if (result.equals(0f) || result.equals(1f)) assertSame(result, box.invoke(mixin, lid));
		}
	}
}
