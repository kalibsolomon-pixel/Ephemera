package com.ephemera.core.terrain;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class UberBufferPolicyTest {
	@Test
	void usableCapacityMatchesTlsfPaddingRules() {
		// Power-of-two alignSize <= 16 needs zero extra padding (TLSF small blocks are 16-byte aligned).
		assertEquals(4096L, UberBufferPolicy.usableCapacity(4096L, 4));
		assertEquals(4096L, UberBufferPolicy.usableCapacity(4096L, 8));
		assertEquals(4096L, UberBufferPolicy.usableCapacity(4096L, 16));
		// Alignment 32 can start at +16 inside a small block, so 32-byte pad must be reserved.
		assertEquals(192L - 32L, UberBufferPolicy.usableCapacity(192L, 32));
		assertFalse(UberBufferPolicy.canUploadInPlace(192L, 32, 190L),
			"190-byte write at +16 offset in a 192-byte block must NOT pass");
		assertTrue(UberBufferPolicy.canUploadInPlace(192L, 32, 160L));
		// Non-power-of-two vertex strides (e.g. 28 or 36 bytes) or >16 alignments reserve alignSize padding.
		assertEquals(4096L - 28L, UberBufferPolicy.usableCapacity(4096L, 28));
		assertEquals(4096L - 36L, UberBufferPolicy.usableCapacity(4096L, 36));
		assertEquals(4096L - 64L, UberBufferPolicy.usableCapacity(4096L, 64));
		assertEquals(0L, UberBufferPolicy.usableCapacity(16L, 64));
		assertEquals(0L, UberBufferPolicy.usableCapacity(0L, 4));
	}

	@Test
	void sameSizeTranslucentResortAlwaysUploadsInPlace() {
		// Index buffers use alignSize = 4 (or 8); same-size re-sort fits even with TLSF remainder + 1/8 rounding.
		assertTrue(UberBufferPolicy.canUploadInPlace(4096L, 4, 4096L));
		assertTrue(UberBufferPolicy.canUploadInPlace(4096L, 8, 3300L));
		// Vertex buffer with 28-byte stride: usable = 4096 - 28 = 4068.
		assertTrue(UberBufferPolicy.canUploadInPlace(4096L, 28, 4068L));
		assertFalse(UberBufferPolicy.canUploadInPlace(4096L, 28, 4069L));
	}

	@Test
	void oversizedBlocksReclaimMemoryWhenMeshShrinksSignificantly() {
		// usable = 8192; maxSlack = 288 + (8192 >>> 3) = 1312 -> stagedSize >= 6880 fits in place.
		assertTrue(UberBufferPolicy.canUploadInPlace(8192L, 4, 6880L));
		assertFalse(UberBufferPolicy.canUploadInPlace(8192L, 4, 6879L));
		// Small block (usable = 512): maxSlack = 288 + 64 = 352 -> stagedSize >= 160 fits.
		assertTrue(UberBufferPolicy.canUploadInPlace(512L, 4, 160L));
		assertFalse(UberBufferPolicy.canUploadInPlace(512L, 4, 159L));
		// Invalid sizes never upload in place.
		assertFalse(UberBufferPolicy.canUploadInPlace(4096L, 4, 0L));
		assertFalse(UberBufferPolicy.canUploadInPlace(4096L, 4, -16L));
	}
}
