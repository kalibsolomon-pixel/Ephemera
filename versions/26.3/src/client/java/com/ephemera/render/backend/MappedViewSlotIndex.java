package com.ephemera.render.backend;

/**
 * Pure slot-index math for the MC 26.3 OpenGL persistent-map view cache: a map range is
 * cacheable when its length is positive, its offset is a multiple of its length, and the
 * resulting index fits {@value #MAX_SLOTS} slots. Power-of-two lengths (every
 * {@code DynamicUniformStorage}-style 256-byte uniform block) replace the 64-bit division with
 * a shift and a mask test.
 */
public final class MappedViewSlotIndex {
	public static final int MAX_SLOTS = 2048;

	private MappedViewSlotIndex() {}

	/** Slot index for {@code [offset, offset + length)}, or -1 when the range is uncacheable. */
	public static int index(long offset, long length) {
		if (length <= 0L || offset < 0L) {
			return -1;
		}
		long index;
		if ((length & (length - 1L)) == 0L) {
			if ((offset & (length - 1L)) != 0L) {
				return -1;
			}
			index = offset >>> Long.numberOfTrailingZeros(length);
		} else {
			if (offset % length != 0L) {
				return -1;
			}
			index = offset / length;
		}
		return index < MAX_SLOTS ? (int) index : -1;
	}
}
