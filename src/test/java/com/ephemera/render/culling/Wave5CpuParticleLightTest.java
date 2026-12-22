package com.ephemera.render.culling;

import com.ephemera.core.render.ParticleSnapshotLayout;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class Wave5CpuParticleLightTest {
    @Test
    void standardFlameAndPortalLightCanChangeButFixedBrightnessCannot() {
        // Transform codes in the quad flags, including vanilla (0) and block-15 (3).
        for (byte code : new byte[]{0, 2, 3, 4, 5}) {
            assertEquals(code == 0 || code == 4 || code == 5, ParticleCullingManager.dynamicLightDependent(code));
        }
    }

    @Test
    void snapshotSizeMatchesVanillaThroughTheWholeFlameLifetime() {
        int flame = ParticleSnapshotLayout.TERM_FLAME_LIGHT | ParticleSnapshotLayout.TERM_FLAME_SIZE;
        for (int age = 0; age < 17; age++) {
            for (float tick : new float[]{0f, 0.125f, 0.53f, 1f}) {
                float f = (age + tick) / 17;
                float size = 0.31f;
                assertEquals(size * (1f - f * f * 0.5f), ParticleCullingManager.gpuQuadSize(size, flame, age, 17, tick));
                assertEquals(size, ParticleCullingManager.gpuQuadSize(size, 0, age, 17, tick));
            }
        }
    }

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
