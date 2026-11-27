package com.ephemera.core.culling;

/**
 * Full-avalanche mixer for shadow-piece cache keys. IEEE-754 symmetric coordinates such as
 * {@code -0.5f} and {@code +0.5f} differ only in bit 31 (with 22 trailing zero bits), so a
 * single-shift hash masked to low bits drops the sign difference and causes massive self-collisions.
 */
public final class ShadowPieceHash {
	private ShadowPieceHash() {}

	public static int mix(int ix, int iy, int iz, int alphaByte) {
		int h = ix * 0x9E3779B1;
		h = Integer.rotateLeft(h, 13) ^ (iy * 0x85EBCA77);
		h = Integer.rotateLeft(h, 13) ^ (iz * 0xC2B2AE3D);
		h = Integer.rotateLeft(h, 13) ^ (alphaByte * 0x27D4EB2D);
		h ^= h >>> 16;
		h *= 0x85EBCA6B;
		h ^= h >>> 13;
		h *= 0xC2B2AE35;
		h ^= h >>> 16;
		return h;
	}
}
