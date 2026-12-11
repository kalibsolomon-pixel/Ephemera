package com.ephemera.core.terrain;

/**
 * Pure TLSF in-place upload eligibility math for {@code UberGpuBuffer.uploadStagedAllocations}.
 *
 * <p>Matches {@code TlsfAllocator}: small blocks (&lt; 256 bytes) are rounded to 16-byte boundaries,
 * so blocks can start at +16 byte offsets. Therefore zero internal alignment padding is guaranteed
 * only when {@code alignSize} is a power of two {@code <= 16}; larger alignments (including 32 and
 * non-power-of-two vertex strides such as 28 or 36) reserve {@code alignSize} bytes of padding so
 * {@code offsetFromHeap} can advance inside the block. Reusing an existing live allocation is safe
 * whenever {@code stagedSize <= allocSize - pad}, with slack allowance covering TLSF's worst-case
 * ~256-byte untrimmed remainder plus 1/8 size-class rounding.
 */
public final class UberBufferPolicy {
	private static final int TLSF_SMALL_BLOCK_ALIGN = 16;
	private static final long BASE_RETAINED_SLACK = 288L;

	private UberBufferPolicy() {}

	/** Returns the worst-case usable byte capacity starting from {@code allocation.getOffsetFromHeap()}. */
	public static long usableCapacity(long allocSize, int alignSize) {
		if (allocSize <= 0L || alignSize < 0) {
			return 0L;
		}
		boolean pow2 = alignSize > 0 && (alignSize & (alignSize - 1)) == 0;
		long pad = (pow2 && alignSize <= TLSF_SMALL_BLOCK_ALIGN) ? 0L : alignSize;
		long usable = allocSize - pad;
		return Math.max(0L, usable);
	}

	/**
	 * True when {@code stagedSize} fits safely into an existing live allocation of {@code allocSize}
	 * bytes without holding excessive dead slack (allowing in-place GPU copy with zero TLSF churn,
	 * zero topology invalidation, and zero chunk draw-plan rebuild).
	 */
	public static boolean canUploadInPlace(long allocSize, int alignSize, long stagedSize) {
		if (stagedSize <= 0L) {
			return false;
		}
		long usable = usableCapacity(allocSize, alignSize);
		if (stagedSize > usable) {
			return false;
		}
		long slack = usable - stagedSize;
		long maxSlack = BASE_RETAINED_SLACK + (usable >>> 3);
		return slack <= maxSlack;
	}
}
