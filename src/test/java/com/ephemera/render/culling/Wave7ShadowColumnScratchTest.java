package com.ephemera.render.culling;

import net.minecraft.client.renderer.entity.state.EntityRenderState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers the Wave 7A single-pass column lookup in {@link FastShadowCache#tryEmitCachedColumns}:
 * emits match the previous lookup-twice loop piece for piece in z -> x order, footprints above the
 * 64-column scratch fall back to a second lookup, a miss emits nothing, and the scratch never
 * retains {@code ColGround} references past the call.
 */
final class Wave7ShadowColumnScratchTest {
    private static final int Y0 = 63;
    private static final int Y1 = 64;
    private static final int SKY = 0;

    private byte[] scanFlags;
    private float[] scanBri;

    @BeforeEach
    void resetCache() throws Exception {
        FastShadowCache.invalidate();
        scanFlags = (byte[]) field("COL_SCAN_FLAGS").get(null);
        scanBri = (float[]) field("COL_SCAN_BRI").get(null);
    }

    private static Field field(String name) throws Exception {
        Field f = FastShadowCache.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Object[] footprintScratch() throws Exception {
        return (Object[]) field("COL_FOOTPRINT").get(null);
    }

    /** Promotes every column in the footprint, varying the ground pattern per column. */
    private void promoteFootprint(int x0, int x1, int z0, int z1, long epoch) {
        for (int z = z0; z <= z1; z++) {
            for (int x = x0; x <= x1; x++) {
                int variant = Math.floorMod(x * 31 + z * 17, 3);
                byte[] flags = variant == 0 ? new byte[] {1, 0} : variant == 1 ? new byte[] {1, 1} : new byte[] {0, 0};
                float[] bri = new float[] {0.25f + 0.25f * variant, 0.5f};
                System.arraycopy(flags, 0, scanFlags, 0, flags.length);
                System.arraycopy(bri, 0, scanBri, 0, bri.length);
                int pieces = flags[0] + flags[1];
                FastShadowCache.recordColumn(x, z, Y0, Y1, SKY, epoch, pieces);
                FastShadowCache.recordColumn(x, z, Y0, Y1, SKY, epoch, pieces);
            }
        }
    }

    private static EntityRenderState stateAt(double x, double y, double z) {
        EntityRenderState state = new EntityRenderState();
        state.x = x;
        state.y = y;
        state.z = z;
        return state;
    }

    /** The pre-Wave-7 emit loop: a second lookupColumn per column. */
    private static List<EntityRenderState.ShadowPiece> lookupTwiceReference(EntityRenderState state, float pow,
            int x0, int x1, int z0, int z1, long epoch) {
        List<EntityRenderState.ShadowPiece> out = new ArrayList<>();
        for (int z = z0; z <= z1; z++) {
            for (int x = x0; x <= x1; x++) {
                FastShadowCache.emitColumn(out, state, pow, x, z, FastShadowCache.lookupColumn(x, z, Y0, Y1, SKY, epoch));
            }
        }
        return out;
    }

    private void assertMatchesReference(int x0, int x1, int z0, int z1, long epoch) throws Exception {
        EntityRenderState state = stateAt(x0 + 0.375, 64.25, z0 - 0.625);
        float pow = 0.9f;
        List<EntityRenderState.ShadowPiece> expected = lookupTwiceReference(state, pow, x0, x1, z0, z1, epoch);
        assertFalse(expected.isEmpty(), "the fixture must emit pieces");

        assertTrue(FastShadowCache.tryEmitCachedColumns(state, pow, x0, x1, Y0, Y1, z0, z1, SKY, epoch));
        assertEquals(expected, state.shadowPieces, "single-pass emits must equal the lookup-twice loop in order");
        for (Object slot : footprintScratch()) {
            assertNull(slot, "the footprint scratch must not retain ColGround references");
        }
    }

    @Test
    void smallFootprintReplaysScratchInVanillaOrder() throws Exception {
        long epoch = 7001;
        promoteFootprint(-2, 1, 5, 7, epoch); // 4 x 3 = 12 columns
        assertMatchesReference(-2, 1, 5, 7, epoch);
    }

    @Test
    void exactly64ColumnsStillUsesScratch() throws Exception {
        long epoch = 7002;
        promoteFootprint(0, 7, 0, 7, epoch); // 8 x 8 = 64 columns
        assertMatchesReference(0, 7, 0, 7, epoch);
    }

    @Test
    void oversizedFootprintFallsBackToSecondLookup() throws Exception {
        long epoch = 7003;
        promoteFootprint(10, 18, -4, 3, epoch); // 9 x 8 = 72 columns
        assertMatchesReference(10, 18, -4, 3, epoch);
    }

    @Test
    void missingColumnEmitsNothingAndClearsScratch() throws Exception {
        long epoch = 7004;
        promoteFootprint(0, 2, 0, 2, epoch);
        EntityRenderState state = stateAt(1.5, 64.25, 1.5);
        // Column x = 3 was never recorded, so the 4 x 3 footprint misses after buffering 3 hits.
        assertFalse(FastShadowCache.tryEmitCachedColumns(state, 0.9f, 0, 3, Y0, Y1, 0, 2, SKY, epoch));
        assertTrue(state.shadowPieces.isEmpty(), "a miss must leave the output untouched for the scan path");
        for (Object slot : footprintScratch()) {
            assertNull(slot, "a miss must clear the hits it buffered");
        }
    }

    @Test
    void orderedFootprintSurvivesColumnEvictionButRecomputesPlacementAndOpacity() throws Exception {
        long epoch = 7309;
        promoteFootprint(1, 3, 2, 4, epoch);
        assertMatchesReference(1, 3, 2, 4, epoch);
        var moved = stateAt(1.875, 64.125, 2.25);
        var expected = lookupTwiceReference(moved, 0.67f, 1, 3, 2, 4, epoch);
        java.util.Arrays.fill((Object[]) field("COL_VAL").get(null), null);
        assertTrue(FastShadowCache.tryEmitCachedColumns(moved, 0.67f, 1, 3, Y0, Y1, 2, 4, SKY, epoch));
        assertEquals(expected, moved.shadowPieces);
        moved.shadowPieces.clear();
        assertFalse(FastShadowCache.tryEmitCachedColumns(moved, 0.67f, 1, 3, Y0, Y1, 2, 4, SKY, epoch + 1));
        assertFalse(FastShadowCache.tryEmitCachedColumns(moved, 0.67f, 1, 3, Y0, Y1, 2, 4, SKY + 1, epoch));
        assertFalse(FastShadowCache.tryEmitCachedColumns(moved, 0.67f, 1, 2, Y0, Y1, 2, 4, SKY, epoch));
        FastShadowCache.invalidate();
        assertFalse(FastShadowCache.tryEmitCachedColumns(moved, 0.67f, 1, 3, Y0, Y1, 2, 4, SKY, epoch));
        assertTrue(moved.shadowPieces.isEmpty());
    }

    @Test
    void visibilityHintsAreOneShotAndMatchBothIdentities() {
        Object entity = new Object(), renderer = new Object();
        var box = new net.minecraft.world.phys.AABB(0, 1, 2, 3, 4, 5);
        VisibilityBounds.begin(renderer, entity);
        VisibilityBounds.record(renderer, entity, box);
        assertSame(box, VisibilityBounds.take(renderer, entity));
        assertNull(VisibilityBounds.take(renderer, entity));
        VisibilityBounds.begin(renderer, entity);
        VisibilityBounds.record(new Object(), entity, box);
        VisibilityBounds.record(renderer, new Object(), box);
        assertNull(VisibilityBounds.take(renderer, entity));
        VisibilityBounds.begin(renderer, entity);
        VisibilityBounds.record(renderer, entity, box);
        VisibilityBounds.begin(renderer, entity);
        assertNull(VisibilityBounds.take(renderer, entity));
    }
}
