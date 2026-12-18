package com.ephemera.core.math;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ChunkMathTest {
    @Test void moduloMatchesJavaAtBoundaries() {
        for (int divisor : new int[]{Integer.MIN_VALUE, -16, -3, 1, 2, 3, 16, 1 << 30}) {
            for (int value : new int[]{Integer.MIN_VALUE, -17, -1, 0, 19, Integer.MAX_VALUE}) {
                assertEquals(Math.floorMod(value, divisor), ChunkMath.floorMod(value, divisor));
            }
        }
        assertThrows(ArithmeticException.class, () -> ChunkMath.floorMod(1, 0));
    }

    @Test void sectionIndexMatchesPaletteOrder() {
        for (int i = 0; i < 4096; i++) assertEquals(i, ChunkMath.sectionIndex(i & 15, i >> 8, i >> 4 & 15));
    }
}
