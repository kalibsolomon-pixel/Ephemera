package com.ephemera.core.culling;

import java.util.Arrays;

/** Exact primitive keys; hash collisions can only evict a result, never reuse another key. */
public final class DirectMappedSweepCache {
    public static final int ENTITY_SLOTS = 2048, BLOCK_ENTITY_SLOTS = 2048;
    public static final long TTL_NANOS = 2_000_000_000L;
    /** Per-slot deterministic jitter step (~31.25 ms x 32 buckets = up to +968.75 ms) to prevent synchronized 2s expiry waves. */
    public static final long TTL_JITTER_STEP_NANOS = 31_250_000L;
    public static final int TTL_JITTER_MASK = 31;
    public static final int MISS = -1, VISIBLE = 0, OCCLUDED = 1;
    // Packed per-slot arrays keep metadata (24 B) and 9 coordinates (36 B) in 2-3 cache lines per hit.
    private final long[] meta;
    private final int[] coordinates;
    private final byte[] results;
    private final int mask;

    public DirectMappedSweepCache(int slots) {
        if (slots < 1 || Integer.bitCount(slots) != 1) throw new IllegalArgumentException("power of two required");
        mask = slots - 1;
        meta = new long[slots * 3];
        coordinates = new int[slots * 9];
        results = new byte[slots];
        clear();
    }
    public void clear() { Arrays.fill(results, (byte) MISS); }
    private int slot(long id) {
        // Full 64-bit avalanche so packed BlockPos.asLong (x<<38 | z<<12 | y) spreads cleanly across all slots.
        long h = id ^ (id >>> 33);
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        return (int) h & mask;
    }
    public int lastResultForId(long id) {
        int s = slot(id);
        return meta[s * 3] == id ? results[s] : MISS;
    }
    public long ttlForId(long id) {
        return ttlForSlot(slot(id));
    }
    private static long ttlForSlot(int s) {
        return TTL_NANOS + (long) (s & TTL_JITTER_MASK) * TTL_JITTER_STEP_NANOS;
    }
    public int lookup(long id, long stamp, long now, int cx, int cy, int cz,
                      int x0, int y0, int z0, int x1, int y1, int z1) {
        int s = slot(id);
        byte r = results[s];
        if (r == MISS) return MISS;
        int m = s * 3;
        long[] meta = this.meta;
        if (meta[m] != id || meta[m + 1] != stamp) return MISS;
        long age = now - meta[m + 2];
        if (age < 0 || age >= ttlForSlot(s)) return MISS;
        int c = s * 9;
        int[] coords = this.coordinates;
        if (coords[c] != cx || coords[c + 1] != cy || coords[c + 2] != cz
                || coords[c + 3] != x0 || coords[c + 4] != y0 || coords[c + 5] != z0
                || coords[c + 6] != x1 || coords[c + 7] != y1 || coords[c + 8] != z1) return MISS;
        return r;
    }
    public void put(long id, long stamp, long now, int cx, int cy, int cz,
                    int x0, int y0, int z0, int x1, int y1, int z1, boolean occluded) {
        int s = slot(id);
        int m = s * 3;
        long[] meta = this.meta;
        meta[m] = id;
        meta[m + 1] = stamp;
        meta[m + 2] = now;
        int c = s * 9;
        int[] coords = this.coordinates;
        coords[c] = cx; coords[c + 1] = cy; coords[c + 2] = cz;
        coords[c + 3] = x0; coords[c + 4] = y0; coords[c + 5] = z0;
        coords[c + 6] = x1; coords[c + 7] = y1; coords[c + 8] = z1;
        results[s] = (byte) (occluded ? OCCLUDED : VISIBLE);
    }
}
