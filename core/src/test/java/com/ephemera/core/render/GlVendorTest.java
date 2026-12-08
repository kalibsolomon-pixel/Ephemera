package com.ephemera.core.render;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class GlVendorTest {
	@Test
	void recognizesVendorNamesAndAbbreviationsAsWords() {
		assertTrue(GlVendor.isAmdOrAtiVendor("ATI Technologies Inc."));
		assertTrue(GlVendor.isAmdOrAtiVendor("Advanced Micro Devices, Inc."));
		assertTrue(GlVendor.isAmdOrAtiVendor("AMD"));
		assertTrue(GlVendor.isAmdOrAtiVendor("Mesa / AMD"));
		assertFalse(GlVendor.isAmdOrAtiVendor("NVIDIA CORPORATION"));
		assertFalse(GlVendor.isAmdOrAtiVendor("Intel"));
		assertFalse(GlVendor.isAmdOrAtiVendor(""));
		assertFalse(GlVendor.isAmdOrAtiVendor(null));
	}
}
