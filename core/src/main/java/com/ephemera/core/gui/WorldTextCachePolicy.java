package com.ephemera.core.gui;

/**
 * Pure-Java hashing, slot-indexing, and frame-TTL policy for Ephemera's render-thread
 * world-space {@code Font.PreparedText} cache (nametags, {@code TextDisplay} holograms, and signs).
 */
public final class WorldTextCachePolicy {
	public static final int SLOT_COUNT = 2048;
	public static final int SLOT_MASK = SLOT_COUNT - 1;
	/** Evict idle entries after 256 frames so transient chat/damage indicators never linger. */
	public static final long MAX_IDLE_FRAMES = 256L;

	private WorldTextCachePolicy() {}

	/**
	 * Computes a well-mixed direct-mapped slot index in {@code [0, SLOT_COUNT)} from the
	 * text-preparation parameters without allocating a key object.
	 */
	public static int slotIndex(
		int textIdentityHash,
		int xBits,
		int yBits,
		int color,
		int backgroundColor,
		int flags
	) {
		return (int) fingerprint(textIdentityHash, xBits, yBits, color, backgroundColor, flags) & SLOT_MASK;
	}

	public static long fingerprint(int sequenceHash, int xBits, int yBits, int color, int backgroundColor, int flags) {
		long h = ((long) sequenceHash << 32) | Integer.toUnsignedLong(xBits);
		h = (h ^ ((long) yBits << 32) ^ Integer.toUnsignedLong(color)) * 0x9E3779B97F4A7C15L
			+ Long.rotateLeft(h, 27);
		h ^= ((long) backgroundColor << 32) | Integer.toUnsignedLong(flags);
		h = (h ^ (h >>> 30)) * 0xBF58476D1CE4E5B9L;
		h = (h ^ (h >>> 27)) * 0x94D049BB133111EBL;
		return h ^ (h >>> 31);
	}

	public static int packFlags(boolean dropShadow, boolean includeEmpty) {
		return (dropShadow ? 1 : 0) | (includeEmpty ? 2 : 0);
	}

	public static boolean isFresh(long currentFrame, long entryFrame) {
		long age = currentFrame - entryFrame;
		return age >= 0L && age <= MAX_IDLE_FRAMES;
	}
}
