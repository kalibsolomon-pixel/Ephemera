package com.ephemera.core.math;

public final class ChunkMath {
    private ChunkMath() {}

    public static int floorMod(int value, int divisor) {
        if (divisor > 0 && (divisor & (divisor - 1)) == 0) {
            return value & (divisor - 1);
        }
        return Math.floorMod(value, divisor);
    }

    public static int sectionIndex(int x, int y, int z) {
        return (y << 8) | (z << 4) | x;
    }
}
