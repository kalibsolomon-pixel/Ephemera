package com.ephemera.render.culling;

import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.util.Mth;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Covers the Wave 2A moving-entity shadow column cache: 2-hit promotion, key isolation
 * (epoch / skyDarken / y-range), exact emit arithmetic relative to the entity, and the shared
 * {@code columnAlpha} parity with the scan-path formula.
 */
final class Wave2HotPathShadowColumnTest {
    private byte[] scanFlags;
    private float[] scanBri;

    @BeforeEach
    void resetCache() throws Exception {
        FastShadowCache.invalidate();
        scanFlags = (byte[]) arrayField("COL_SCAN_FLAGS").get(null);
        scanBri = (float[]) arrayField("COL_SCAN_BRI").get(null);
    }

    private static Field arrayField(String name) throws Exception {
        Field f = FastShadowCache.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static int colMaxY() throws Exception {
        return (int) arrayField("COL_MAX_Y").get(null);
    }

    private void setScanColumn(byte[] flags, float[] brightness) {
        System.arraycopy(flags, 0, scanFlags, 0, flags.length);
        System.arraycopy(brightness, 0, scanBri, 0, brightness.length);
    }

    @Test
    void columnPromotesOnSecondSightThenEmitsExactRelativePieces() throws Exception {
        int epoch = 1000;
        // Ground cell at y=63 with brightness 0.8, empty cell at y=64; matches the scan-path scratch.
        setScanColumn(new byte[] {1, 0}, new float[] {0.8f, 0.0f});

        FastShadowCache.recordColumn(10, -5, 63, 64, 0, epoch, 1);
        assertNull(FastShadowCache.lookupColumn(10, -5, 63, 64, 0, epoch),
            "first sight only claims the slot; the payload promotes on the second hit");

        FastShadowCache.recordColumn(10, -5, 63, 64, 0, epoch, 1);
        FastShadowCache.ColGround col = FastShadowCache.lookupColumn(10, -5, 63, 64, 0, epoch);
        assertNotNull(col);
        assertEquals(2, col.yRange);
        assertEquals(1, col.pieces);

        EntityRenderState state = new EntityRenderState();
        state.x = 10.5;
        state.y = 64.25;
        state.z = -3.75;
        FastShadowCache.emitColumn(state.shadowPieces, state, 0.9f, 10, -5, col);
        assertEquals(1, state.shadowPieces.size());
        EntityRenderState.ShadowPiece piece = state.shadowPieces.get(0);
        assertEquals(10 - 10.5, piece.relativeX(), 1e-6f);
        assertEquals(63 - 64.25, piece.relativeY(), 1e-6f);
        assertEquals(-5 - (-3.75), piece.relativeZ(), 1e-6f);
        assertEquals(FastShadowCache.columnAlpha(0.9f, (float) (64.25 - 63), 0.8f), piece.alpha(), 0.0f);
        assertEquals(0.11f, piece.alpha(), 1e-6f);
    }

    @Test
    void emitPreservesVanillaScanOrderAcrossColumns() throws Exception {
        int epoch = 2000;
        setScanColumn(new byte[] {1, 1}, new float[] {1.0f, 0.5f});
        FastShadowCache.recordColumn(3, 7, 63, 64, 0, epoch, 2);
        FastShadowCache.recordColumn(3, 7, 63, 64, 0, epoch, 2);
        setScanColumn(new byte[] {1, 0}, new float[] {1.0f, 0.0f});
        FastShadowCache.recordColumn(4, 7, 63, 64, 0, epoch, 1);
        FastShadowCache.recordColumn(4, 7, 63, 64, 0, epoch, 1);

        EntityRenderState state = new EntityRenderState();
        state.x = 0;
        state.y = 64;
        state.z = 0;
        List<EntityRenderState.ShadowPiece> out = state.shadowPieces;
        for (int bx = 3; bx <= 4; bx++) {
            FastShadowCache.emitColumn(out, state, 1.0f, bx, 7,
                FastShadowCache.lookupColumn(bx, 7, 63, 64, 0, epoch));
        }
        assertEquals(3, out.size());
        assertEquals(3.0f, out.get(0).relativeX(), 1e-6f);
        assertEquals(4.0f, out.get(2).relativeX(), 1e-6f);
    }

    @Test
    void keysAreIsolatedByEpochSkyDarkenAndVerticalRange() {
        int epoch = 3000;
        setScanColumn(new byte[] {1, 0}, new float[] {0.5f, 0.0f});
        FastShadowCache.recordColumn(-2, 9, 63, 64, 0, epoch, 1);
        FastShadowCache.recordColumn(-2, 9, 63, 64, 0, epoch, 1);

        assertNotNull(FastShadowCache.lookupColumn(-2, 9, 63, 64, 0, epoch));
        assertNull(FastShadowCache.lookupColumn(-2, 9, 63, 64, 0, epoch + 1),
            "a bumped epoch must invalidate the column");
        assertNull(FastShadowCache.lookupColumn(-2, 9, 63, 64, 1, epoch),
            "a different skyDarken is a different column key");
        assertNull(FastShadowCache.lookupColumn(-2, 9, 62, 64, 0, epoch),
            "a different y-range is a different column key");
        assertNull(FastShadowCache.lookupColumn(-1, 9, 63, 64, 0, epoch),
            "a different column position is a different key");
    }

    @Test
    void columnAlphaMatchesScanPathFormulaAndClamps() {
        for (float pow : new float[] {0.0f, 0.25f, 0.9f, 2.0f}) {
            for (float dy : new float[] {0.0f, 0.5f, 1.25f, 9.0f}) {
                for (float bri : new float[] {0.25f, 0.8f, 1.0f}) {
                    float expected = Mth.clamp((pow - dy * 0.5f) * 0.5f * bri, 0.0f, 1.0f);
                    assertEquals(expected, FastShadowCache.columnAlpha(pow, dy, bri), 0.0f,
                        "emit-path alpha must be bit-identical to the scan-path formula");
                }
            }
        }
        assertEquals(0.0f, FastShadowCache.columnAlpha(0.0f, 10.0f, 1.0f), 0.0f, "negative power clamps to 0");
        assertEquals(1.0f, FastShadowCache.columnAlpha(8.0f, 0.0f, 1.0f), 0.0f, "large power clamps to 1");
    }

    @Test
    void vanillaVerticalSpanFitsTheCache() throws Exception {
        // vanilla y0..y1 = floor(y) down to floor(y - min(pow*2 - 1, radius)) with radius <= 32,
        // so the span never exceeds radius + 1 <= 33: the COL_MAX_Y bound must cover it.
        assertTrue(colMaxY() >= 33);
    }
}
