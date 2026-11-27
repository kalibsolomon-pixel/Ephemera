package com.ephemera.core.worldgen;

import org.junit.jupiter.api.Test;

import java.util.BitSet;

import static org.junit.jupiter.api.Assertions.*;

class OreFeatureScratchTest {
	@Test
	void reusesBoundedBuffersAndGuardsReentrancy() {
		OreFeatureScratch s = OreFeatureScratch.tryLease();
		assertNotNull(s);
		try {
			assertNull(OreFeatureScratch.tryLease(), "Nested re-entrant lease must return null");
			double[] c1 = s.acquireCoords(17);
			assertTrue(c1.length >= 68);
			BitSet b1 = s.acquireBitSet(8, 8);
			b1.set(42);
			assertTrue(b1.get(42));
		} finally {
			s.release();
		}

		OreFeatureScratch s2 = OreFeatureScratch.tryLease();
		assertSame(s, s2);
		try {
			double[] c2 = s2.acquireCoords(9);
			assertTrue(c2.length >= 36);
			BitSet b2 = s2.acquireBitSet(8, 8);
			assertFalse(b2.get(42), "BitSet must be cleared between leases");
			// Oversized requests must allocate fresh without pinning.
			double[] huge = s2.acquireCoords(OreFeatureScratch.MAX_POOLED_SIZE + 1);
			assertEquals((OreFeatureScratch.MAX_POOLED_SIZE + 1) * 4, huge.length);
			BitSet hugeBits = s2.acquireBitSet(64, 32); // 131072 > 65536
			assertNotSame(b2, hugeBits);
			// Three-factor long overflow (1e9 * 1e9 * 10 wraps long, int product is negative -> vanilla NegativeArraySizeException).
			assertFalse(OreFeatureScratch.fitsPooledBitSet(1_000_000_000, 10));
			assertFalse(OreFeatureScratch.fitsPooledBitSet(-1, 8));
			assertThrows(NegativeArraySizeException.class, () -> s2.acquireBitSet(1_000_000_000, 10));
			// Out-of-range growth on the pooled BitSet must be discarded on release.
			b2.set(OreFeatureScratch.MAX_POOLED_BITS + 512);
		} finally {
			s2.release();
		}
		assertFalse(s2.isInUse());
		assertEquals(0, s2.retainedBitSetSize(), "Overgrown pooled BitSet must be discarded on release");
	}
}
