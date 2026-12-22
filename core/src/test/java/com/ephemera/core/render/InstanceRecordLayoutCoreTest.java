package com.ephemera.core.render;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class InstanceRecordLayoutCoreTest {
	@Test
	void normalBytesMatchVanillaQuantization() {
		assertEquals(127, InstanceRecordLayout.normalByte(1f));
		assertEquals(0x81, InstanceRecordLayout.normalByte(-1f));
		assertEquals(127, InstanceRecordLayout.normalByte(3f), "clamped");
		assertEquals(0, InstanceRecordLayout.normalByte(Float.NaN));
		assertEquals(63, InstanceRecordLayout.normalByte(0.5f), "truncates toward zero");
		assertEquals((byte) -63 & 0xFF, InstanceRecordLayout.normalByte(-0.5f));
	}

	@Test
	void negativeFacesDecodeToTheExactNegationVanillaWouldStore() {
		float[] samples = {1f, -1f, 0.70710677f, -0.33333334f, 0.0001f, 0f};
		for (float x : samples) {
			for (float y : samples) {
				int packed = InstanceRecordLayout.packNormal(x, y, 0.25f);
				int negX = InstanceRecordLayout.normalByte(-x);
				assertEquals(Math.max((byte) negX / 127f, -1f),
					InstanceRecordLayout.decodeNormal(packed, 0, InstanceRecordLayout.NORMAL_NEG_X), "x " + x);
				assertEquals(Math.max((byte) InstanceRecordLayout.normalByte(y) / 127f, -1f),
					InstanceRecordLayout.decodeNormal(packed, 1, InstanceRecordLayout.NORMAL_POS_Y), "y " + y);
			}
		}
	}

	@Test
	void axisNormalCodesAndShortUnpacking() {
		assertEquals(InstanceRecordLayout.NORMAL_POS_X, InstanceRecordLayout.normalCode(1f, 0f, 0f));
		assertEquals(InstanceRecordLayout.NORMAL_NEG_Z, InstanceRecordLayout.normalCode(-0f, 0f, -1f));
		assertEquals(-1, InstanceRecordLayout.normalCode(0.7f, 0.7f, 0f));
		int light = 0x00F000A0;
		assertEquals(0xA0, InstanceRecordLayout.lowShort(light));
		assertEquals(0xF0, InstanceRecordLayout.highShort(light));
		assertEquals(14, InstanceRecordLayout.partTexel(3));
		assertEquals(InstanceRecordLayout.HEADER_TEXELS + 7 * InstanceRecordLayout.TEXELS_PER_PART, InstanceRecordLayout.instanceTexels(7));
	}
}
