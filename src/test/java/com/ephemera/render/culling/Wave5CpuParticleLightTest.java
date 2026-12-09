package com.ephemera.render.culling;

import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class Wave5CpuParticleLightTest {
    @Test
    void subBlockMovementReusesLightUntilTheParticleCrossesACellBoundary() {
        long epoch = 29L;
        LightCache cache = new LightCache((epoch << 1) | 1L, -2, 64, 7);

        assertEquals(cache.ephemera$lightState(), stateAt(cache, epoch, -1.875, 64.0, 7.125));
        assertEquals(cache.ephemera$lightState(), stateAt(cache, epoch, -1.125, 64.875, 7.875));
        assertEquals(0L, stateAt(cache, epoch, -1.0, 64.875, 7.875));
        assertEquals(0L, stateAt(cache, epoch, -1.125, 65.0, 7.875));
        assertEquals(0L, stateAt(cache, epoch, -1.125, 64.875, 8.0));
    }

    @Test
    void loadedAndUnloadedEntriesExpireAtTheNextEpoch() {
        long epoch = 100L;
        for (long loaded = 0L; loaded <= 1L; loaded++) {
            long state = (epoch << 1) | loaded;
            LightCache cache = new LightCache(state, 0, 0, 0);

            assertEquals(state, stateAt(cache, epoch, 0.5, 0.5, 0.5));
            assertEquals(0L, stateAt(cache, epoch - 1, 0.5, 0.5, 0.5));
            assertEquals(0L, stateAt(cache, epoch + 1, 0.5, 0.5, 0.5));
        }
    }

    @Test
    void packedPositionAliasesRemainDifferentCells() {
        long epoch = 29L;
        LightCache cache = new LightCache((epoch << 1) | 1L, 0, 0, 0);

        assertEquals(BlockPos.asLong(0, 0, 0), BlockPos.asLong(0, 4096, 0));
        assertEquals(0L, stateAt(cache, epoch, 0.0, 4096.0, 0.0));
    }

    private static long stateAt(LightCache cache, long epoch, double x, double y, double z) {
        return ParticleCullingManager.cachedLightState(cache, epoch, Mth.floor(x), Mth.floor(y), Mth.floor(z));
    }

    private record LightCache(long ephemera$lightState, int ephemera$lightX, int ephemera$lightY,
                              int ephemera$lightZ) implements ParticleOcclusionCacheAccess {
        @Override public long ephemera$occKey() { throw new UnsupportedOperationException(); }
        @Override public long ephemera$occState() { throw new UnsupportedOperationException(); }
        @Override public void ephemera$setOccCache(long key, long state) { throw new UnsupportedOperationException(); }
        @Override public int ephemera$lightValue() { throw new UnsupportedOperationException(); }
        @Override public void ephemera$setLightCache(long state, int x, int y, int z, int value) {
            throw new UnsupportedOperationException();
        }
    }
}
