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

	@Test
	void tellsIntegratedGraphicsFromCards() {
		for (String name : new String[] {"Intel(R) HD Graphics 4000", "Intel(R) HD Graphics", "Mesa Intel(R) HD Graphics 2500 (IVB GT1)",
				"Intel(R) UHD Graphics 630", "Intel(R) Iris(R) Xe Graphics", "Intel(R) Arc(TM) Graphics", "Intel(R) Arc(TM) 140V GPU (16GB)"}) {
			assertTrue(GlVendor.isIntegrated(name, "Intel"), name);
		}
		for (String name : new String[] {"AMD Radeon(TM) Graphics", "AMD Radeon(TM) Vega 8 Graphics", "AMD Radeon(TM) RX Vega 11 Graphics",
				"AMD Radeon(TM) R5 Graphics", "AMD Radeon 780M Graphics", "AMD Radeon(TM) 610M", "AMD Radeon HD 7660G",
				"AMD Radeon Graphics (radeonsi, renoir, LLVM 15.0.7)"}) {
			assertTrue(GlVendor.isIntegrated(name, "ATI Technologies Inc."), name);
		}
		for (String name : new String[] {"AMD Radeon RX 9070 XT", "Radeon RX Vega", "AMD Radeon RX 6700M", "AMD Radeon R7 200 Series",
				"AMD Radeon R9 380 Series", "AMD Radeon HD 7700 Series", "AMD Radeon RX 6800 (radeonsi, navi21, LLVM 15.0.7)"}) {
			assertFalse(GlVendor.isIntegrated(name, "ATI Technologies Inc."), name);
		}
		assertTrue(GlVendor.isIntelIntegrated("Intel(R) HD Graphics 4000", "Intel"));
		assertFalse(GlVendor.isIntelIntegrated("Intel(R) Arc(TM) A770 Graphics", "Intel"));
		assertFalse(GlVendor.isIntelIntegrated("AMD Radeon 780M Graphics", "ATI Technologies Inc."));
		assertFalse(GlVendor.isIntegrated("Intel(R) Arc(TM) A770 Graphics", "Intel"));
		assertFalse(GlVendor.isIntegrated("Intel(R) Arc(TM) B580 Graphics", "Intel"));
		assertFalse(GlVendor.isIntegrated("Quadro RTX 4000/PCIe/SSE2", "NVIDIA Corporation"));
		assertFalse(GlVendor.isIntegrated("Intel(R) HD Graphics 4000", null));
		assertFalse(GlVendor.isIntegrated(null, "Intel"));
	}
}
