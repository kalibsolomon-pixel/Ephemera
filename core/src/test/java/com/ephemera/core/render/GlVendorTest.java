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

	@Test
	void recognizesIntelGen7ByRendererName() {
		assertTrue(GlVendor.couldBeIntelGen7("Intel(R) HD Graphics 4000", "Intel"));
		assertTrue(GlVendor.couldBeIntelGen7("Intel(R) HD Graphics 2500", "Intel"));
		assertTrue(GlVendor.couldBeIntelGen7("Intel(R) HD Graphics", "Intel"));
		assertTrue(GlVendor.couldBeIntelGen7("Mesa Intel(R) HD Graphics (BYT)", "Intel Open Source Technology Center"));
		assertFalse(GlVendor.couldBeIntelGen7("Intel(R) HD Graphics 4600", "Intel"));
		assertFalse(GlVendor.couldBeIntelGen7("Intel(R) UHD Graphics 630", "Intel"));
		assertFalse(GlVendor.couldBeIntelGen7("Intel(R) Arc(TM) A770 Graphics", "Intel"));
		assertFalse(GlVendor.couldBeIntelGen7("Quadro RTX 4000/PCIe/SSE2", "NVIDIA Corporation"));
		assertFalse(GlVendor.couldBeIntelGen7(null, "Intel"));
		assertFalse(GlVendor.couldBeIntelGen7("Intel(R) HD Graphics 4000", null));
	}
}
