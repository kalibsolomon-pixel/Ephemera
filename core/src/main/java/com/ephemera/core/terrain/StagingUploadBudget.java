package com.ephemera.core.terrain;

/** Per-pass upload allowance for Minecraft's append-only terrain staging buffer. */
public final class StagingUploadBudget {
	private StagingUploadBudget() {}

	public static int limit(int base, boolean capped, int offset, long capacity, boolean appendFailed) {
		if (appendFailed || capacity <= 0) return Integer.MAX_VALUE;
		// Keep high-watermark drains bounded until an append actually fails
		// so a layer cannot allocate several heaps and upload the whole arena at once.
		if (offset >= capacity * 80 / 100) return Math.max(base, capped ? 48 : 112);
		if (offset >= capacity * 65 / 100) return Math.max(base, capped ? 32 : 80);
		// The write offset only resets when all outstanding handles retire. With
		// one upload per busy frame even a 4x boost can fall behind construction.
		// Ramp up to eight at quarter capacity and sixteen at half capacity.
		int floor = (int) (32L * offset / capacity);
		int limit = base;
		if (offset >= capacity / 2) limit = Math.min(base * 4, capped ? 24 : 64);
		else if (offset >= capacity * 35 / 100) limit = Math.min(base * 2, capped ? 16 : 36);
		return Math.max(floor, Math.max(base, limit));
	}
}
