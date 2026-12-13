package com.ephemera.core.terrain;

/** Remember where to look first, never whether a chunk is still ready. */
public final class SectionNeighborChecks<S, L> {
	@FunctionalInterface
	public interface Probe<S, L> {
		boolean ready(S storage, L light, int x, int z, int stamp);
	}

	private static final byte[] DX = {-1, 0, 1, 0, -1, -1, 1, 1};
	private static final byte[] DZ = {0, -1, 0, 1, -1, 1, -1, 1};
	private final byte[] first;
	private final Probe<S, L> probe;

	public SectionNeighborChecks(int slots, Probe<S, L> probe) {
		this.first = new byte[slots];
		this.probe = probe;
	}

	public boolean allReady(int slot, int x, int z, S storage, L light, int stamp) {
		int hint = first[slot];
		for (int i = 0; i < 8; i++) {
			// Swap the previously missing neighbor with west. Even after slot
			// reuse, a successful scan must check all eight current neighbors.
			int side = i == 0 ? hint : i == hint ? 0 : i;
			if (!probe.ready(storage, light, x + DX[side], z + DZ[side], stamp)) {
				first[slot] = (byte) side;
				return false;
			}
		}
		return true;
	}
}
