package com.ephemera.render.culling;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.culling.ShadowGroundCacheCore;
import com.ephemera.core.culling.ShadowPieceHash;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.Lightmap;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Caches static invisible/full-cube ground blocks, raw block brightness, whole-entity shadow
 * geometry (camera-distance-independent), and pixel-exact immutable {@link EntityRenderState.ShadowPiece}
 * records across frames.
 *
 * <p>Uses dedicated shadow terrain and light invalidation epochs covering all block-state changes
 * (including non-occluding blocks such as glass, ice, slabs, and stairs), chunk load/unload,
 * light engine updates, and {@link Level#getSkyDarken()}.
 */
public final class FastShadowCache {
    private static final ShadowGroundCacheCore CACHE = new ShadowGroundCacheCore(4096);

    // 2-way set-associative immutable ShadowPiece record intern table (keyed by rx, ry, rz, alphaByte).
    private static final int PIECE_SETS = 2048;
    private static final int PIECE_SET_MASK = PIECE_SETS - 1;
    private static final int PIECE_SLOTS = PIECE_SETS * 2;
    private static final int[] PIECE_RX = new int[PIECE_SLOTS];
    private static final int[] PIECE_RY = new int[PIECE_SLOTS];
    private static final int[] PIECE_RZ = new int[PIECE_SLOTS];
    private static final int[] PIECE_ALPHA_BYTE = new int[PIECE_SLOTS];
    private static final EntityRenderState.ShadowPiece[] PIECE_VAL = new EntityRenderState.ShadowPiece[PIECE_SLOTS];
    private static final byte[] PIECE_VICTIM = new byte[PIECE_SETS];

    // 4096-entry direct-mapped render-thread brightness cache for level.getMaxLocalRawBrightness(pos).
    private static final int BRIGHT_SIZE = 4096;
    private static final int BRIGHT_MASK = BRIGHT_SIZE - 1;
    private static final int[] BRIGHT_X = new int[BRIGHT_SIZE];
    private static final int[] BRIGHT_Y = new int[BRIGHT_SIZE];
    private static final int[] BRIGHT_Z = new int[BRIGHT_SIZE];
    private static final int[] BRIGHT_SKY = new int[BRIGHT_SIZE];
    private static final long[] BRIGHT_EPOCH = new long[BRIGHT_SIZE];
    private static final byte[] BRIGHT_VAL = new byte[BRIGHT_SIZE];

    // 2-way set-associative camera-independent whole-entity shadow geometry cache (1024 sets x 2 = 2048 slots).
    private static final int GEOM_SETS = 1024;
    private static final int GEOM_SET_MASK = GEOM_SETS - 1;
    private static final int GEOM_SLOTS = GEOM_SETS * 2;
    private static final int MAX_GEOM_PIECES = 16;
    private static final long[] GEOM_X = new long[GEOM_SLOTS];
    private static final long[] GEOM_Y = new long[GEOM_SLOTS];
    private static final long[] GEOM_Z = new long[GEOM_SLOTS];
    private static final int[] GEOM_RAD = new int[GEOM_SLOTS];
    private static final int[] GEOM_Y0 = new int[GEOM_SLOTS];
    private static final int[] GEOM_Y1 = new int[GEOM_SLOTS];
    private static final int[] GEOM_SKY = new int[GEOM_SLOTS];
    private static final long[] GEOM_EPOCH = new long[GEOM_SLOTS];
    private static final ShadowGeom[] GEOM_VAL = new ShadowGeom[GEOM_SLOTS];
    private static final byte[] GEOM_VICTIM = new byte[GEOM_SETS];

    // Scratch arrays for collecting a miss frame's static shadow geometry without allocation.
    private static final float[] SCRATCH_RX = new float[MAX_GEOM_PIECES];
    private static final float[] SCRATCH_RY = new float[MAX_GEOM_PIECES];
    private static final float[] SCRATCH_RZ = new float[MAX_GEOM_PIECES];
    private static final float[] SCRATCH_DY = new float[MAX_GEOM_PIECES];
    private static final float[] SCRATCH_BRI = new float[MAX_GEOM_PIECES];
    private static final BlockPos.MutableBlockPos BELOW = new BlockPos.MutableBlockPos();
    private static final BlockPos.MutableBlockPos PROBE_POS = new BlockPos.MutableBlockPos();
    private static final BlockPos.MutableBlockPos FALLBACK_POS = new BlockPos.MutableBlockPos();

    /** Reused render-thread scratch position for the per-piece fallback loop in ShadowGroundCacheMixin. */
    public static BlockPos.MutableBlockPos fallbackPos() {
        return FALLBACK_POS;
    }

    // 2-way set-associative per-column ground/brightness cache for MOVING entities: the whole-entity
    // geometry cache keys on exact position bit patterns, which churn every frame while a mob walks,
    // forcing a full block-column rescan (JFR: ArrayList.grow 36 MB + repeated chunk/light probes).
    // Columns are keyed by (bx, bz, y0, y1, skyDarken, epoch); emits recompute only the relative
    // (rx, ry, rz) and pow-dependent alpha from the cached ground cells.
    private static final int COL_SETS = 1024;
    private static final int COL_SET_MASK = COL_SETS - 1;
    private static final int COL_SLOTS = COL_SETS * 2;
    private static final int COL_MAX_Y = 40; // vanilla y0..y1 span: floor(y) - floor(y - min(pow*2-1, radius)); radius <= 32
    private static final int[] COL_BX = new int[COL_SLOTS];
    private static final int[] COL_BZ = new int[COL_SLOTS];
    private static final int[] COL_Y0 = new int[COL_SLOTS];
    private static final int[] COL_Y1 = new int[COL_SLOTS];
    private static final int[] COL_SKY = new int[COL_SLOTS];
    private static final long[] COL_EPOCH = new long[COL_SLOTS];
    private static final ColGround[] COL_VAL = new ColGround[COL_SLOTS];
    private static final byte[] COL_VICTIM = new byte[COL_SETS];
    // Per-column population scratch (render thread only, non-reentrant inside the scan loop).
    private static final byte[] COL_SCAN_FLAGS = new byte[COL_MAX_Y];
    private static final float[] COL_SCAN_BRI = new float[COL_MAX_Y];
    // Footprint lookup scratch so the presence pass and the emit pass share one lookupColumn per
    // column (render thread only); slots are nulled before tryEmitCachedColumns returns.
    private static final int COL_FOOTPRINT_MAX = 64;
    private static final ColGround[] COL_FOOTPRINT = new ColGround[COL_FOOTPRINT_MAX];

    // Direct-mapped, render-thread only. The values contain immutable ground data, never
    // entities, level references, positions relative to the caster, or computed opacity.
    private static final Footprint[] FOOTPRINTS = new Footprint[512];

    private static final class Footprint {
        int x0, x1, y0, y1, z0, z1, sky, pieces;
        long epoch;
        ColGround[] columns;

        boolean matches(int ax, int bx, int ay, int by, int az, int bz, int dark, long generation) {
            return epoch == generation && sky == dark && x0 == ax && x1 == bx && y0 == ay && y1 == by
                && z0 == az && z1 == bz;
        }
    }

    static final class ColGround {
        final int y0;
        final int yRange;
        final int pieces;
        final byte[] pieceAt;
        final float[] brightness;

        ColGround(int y0, int yRange, int pieces, byte[] pieceAt, float[] brightness) {
            this.y0 = y0;
            this.yRange = yRange;
            this.pieces = pieces;
            this.pieceAt = pieceAt;
            this.brightness = brightness;
        }
    }

    private static final long FULL_CUBE = 1, INVISIBLE = 2, FALLBACK = 3;
    private static final AABB UNIT_BOUNDS = new AABB(0, 0, 0, 1, 1, 1);

    private static long shadowTerrainEpoch = 1L;
    private static long shadowLightEpoch = 1L;
    private static long combinedEpoch = 1L;
    private static ClientLevel lastLevel;

    private static final class ShadowGeom {
        final int count;
        final float[] rx;
        final float[] ry;
        final float[] rz;
        final float[] dy;
        final float[] brightness;
        int lastPowBits;
        boolean lastPiecesValid;
        boolean fillingPieces;
        EntityRenderState.ShadowPiece[] lastPieces;

        ShadowGeom(int count, float[] rx, float[] ry, float[] rz, float[] dy, float[] brightness) {
            this.count = count;
            this.rx = rx;
            this.ry = ry;
            this.rz = rz;
            this.dy = dy;
            this.brightness = brightness;
        }
    }

    private static final ShadowGeom EMPTY_GEOM = new ShadowGeom(0, new float[0], new float[0], new float[0], new float[0], new float[0]);

    static {
        Arrays.fill(PIECE_ALPHA_BYTE, -1);
    }

    private FastShadowCache() { }

    public static void bumpTerrainEpoch() {
        shadowTerrainEpoch++;
        combinedEpoch++;
    }

    public static void bumpLightEpoch() {
        shadowLightEpoch++;
        combinedEpoch++;
    }

    public static void invalidate() {
        CACHE.clear();
        Arrays.fill(PIECE_VAL, null);
        Arrays.fill(PIECE_ALPHA_BYTE, -1);
        Arrays.fill(GEOM_VAL, null);
        Arrays.fill(GEOM_EPOCH, 0L);
        Arrays.fill(BRIGHT_EPOCH, 0L);
        Arrays.fill(COL_VAL, null);
        Arrays.fill(FOOTPRINTS, null);
        Arrays.fill(COL_EPOCH, 0L);
        shadowTerrainEpoch++;
        shadowLightEpoch++;
        combinedEpoch++;
        lastLevel = null;
    }

    /** Drops the previous-level reference; the next level seen bumps every epoch as before. */
    public static void releaseLevel() {
        lastLevel = null;
    }

    public static AABB bounds(VoxelShape shape) {
        return EphemeraCommon.config().entityRendererDirectCache && shape == Shapes.block() ? UNIT_BOUNDS : shape.bounds();
    }

    public static AABB cachedFullCubeBounds(VoxelShape shape) {
        return EphemeraCommon.config().entityRendererDirectCache && shape == Shapes.block() ? UNIT_BOUNDS : null;
    }

    private static void syncLevel(ClientLevel level) {
        if (level != lastLevel) {
            lastLevel = level;
            shadowTerrainEpoch++;
            shadowLightEpoch++;
            combinedEpoch++;
        }
    }

    private static int cachedBrightness(Level level, BlockPos pos, int x, int y, int z, int skyDarken, long epoch) {
        int slot = (x * 73428767 ^ y * 912931 ^ z * 438289) & BRIGHT_MASK;
        if (BRIGHT_EPOCH[slot] == epoch && BRIGHT_X[slot] == x && BRIGHT_Y[slot] == y
                && BRIGHT_Z[slot] == z && BRIGHT_SKY[slot] == skyDarken) {
            return BRIGHT_VAL[slot] & 0xFF;
        }
        int light = level.getMaxLocalRawBrightness(pos);
        BRIGHT_X[slot] = x;
        BRIGHT_Y[slot] = y;
        BRIGHT_Z[slot] = z;
        BRIGHT_SKY[slot] = skyDarken;
        BRIGHT_EPOCH[slot] = epoch;
        BRIGHT_VAL[slot] = (byte) light;
        return light;
    }

    private static EntityRenderState.ShadowPiece internPiece(float rx, float ry, float rz, float alpha) {
        int ix = Float.floatToRawIntBits(rx);
        int iy = Float.floatToRawIntBits(ry);
        int iz = Float.floatToRawIntBits(rz);
        int alphaByte = Mth.floor(alpha * 255.0f);
        int set = ShadowPieceHash.mix(ix, iy, iz, alphaByte) & PIECE_SET_MASK;
        int s0 = set << 1;
        int s1 = s0 + 1;

        if (PIECE_RX[s0] == ix && PIECE_RY[s0] == iy && PIECE_RZ[s0] == iz && PIECE_ALPHA_BYTE[s0] == alphaByte) {
            EntityRenderState.ShadowPiece piece = PIECE_VAL[s0];
            if (piece == null) {
                piece = new EntityRenderState.ShadowPiece(rx, ry, rz, Shapes.block(), alpha);
                PIECE_VAL[s0] = piece;
            }
            PIECE_VICTIM[set] = 1;
            return piece;
        }
        if (PIECE_RX[s1] == ix && PIECE_RY[s1] == iy && PIECE_RZ[s1] == iz && PIECE_ALPHA_BYTE[s1] == alphaByte) {
            EntityRenderState.ShadowPiece piece = PIECE_VAL[s1];
            if (piece == null) {
                piece = new EntityRenderState.ShadowPiece(rx, ry, rz, Shapes.block(), alpha);
                PIECE_VAL[s1] = piece;
            }
            PIECE_VICTIM[set] = 0;
            return piece;
        }
        int victim = PIECE_VICTIM[set] & 1;
        int slot = s0 + victim;
        PIECE_VICTIM[set] = (byte) (victim ^ 1);
        PIECE_RX[slot] = ix;
        PIECE_RY[slot] = iy;
        PIECE_RZ[slot] = iz;
        PIECE_ALPHA_BYTE[slot] = alphaByte;
        PIECE_VAL[slot] = null;
        return new EntityRenderState.ShadowPiece(rx, ry, rz, Shapes.block(), alpha);
    }

    /** Exact alpha parity with the scan path: {@code clamp((pow - dy * 0.5) * 0.5 * brightness, 0, 1)}. */
    static float columnAlpha(float pow, float dy, float brightness) {
        return Math.clamp((pow - dy * 0.5f) * 0.5f * brightness, 0.0f, 1.0f);
    }

    private static int mixColKey(int bx, int bz, int y0, int y1, int skyDarken) {
        long h = (bx * 0x9E3779B97F4A7C15L) ^ (bz * 0xBF58476D1CE4E5B9L)
            ^ (((long) y0 << 20) | ((long) y1 << 6) ^ ((long) skyDarken << 36));
        h ^= h >>> 33;
        h *= 0xFF51AFD7ED558CCDL;
        return (int) (h ^ (h >>> 33));
    }

    private static int colSetFor(int bx, int bz, int y0, int y1, int skyDarken) {
        return mixColKey(bx, bz, y0, y1, skyDarken) & COL_SET_MASK;
    }

    private static boolean colKeyMatches(int s, int bx, int bz, int y0, int y1, int skyDarken, long epoch) {
        return COL_EPOCH[s] == epoch && COL_BX[s] == bx && COL_BZ[s] == bz
            && COL_Y0[s] == y0 && COL_Y1[s] == y1 && COL_SKY[s] == skyDarken;
    }

    /** Promoted (2-hit) payload lookup; touches the victim bit like the other 2-way tables. */
    static ColGround lookupColumn(int bx, int bz, int y0, int y1, int skyDarken, long epoch) {
        int set = colSetFor(bx, bz, y0, y1, skyDarken);
        int s0 = set << 1;
        if (colKeyMatches(s0, bx, bz, y0, y1, skyDarken, epoch)) {
            COL_VICTIM[set] = 1;
            return COL_VAL[s0];
        }
        int s1 = s0 + 1;
        if (colKeyMatches(s1, bx, bz, y0, y1, skyDarken, epoch)) {
            COL_VICTIM[set] = 0;
            return COL_VAL[s1];
        }
        return null;
    }

    /**
     * Records a fully-scanned column. First sight under the epoch claims a victim slot (payload
     * null); the second hit promotes the {@link ColGround} payload, so a mob walking straight
     * across stable ground starts hitting the column cache on the frame after its first pass.
     */
    static void recordColumn(int bx, int bz, int y0, int y1, int skyDarken, long epoch, int pieces) {
        int set = colSetFor(bx, bz, y0, y1, skyDarken);
        int s0 = set << 1;
        int s1 = s0 + 1;
        if (colKeyMatches(s0, bx, bz, y0, y1, skyDarken, epoch)) {
            if (COL_VAL[s0] == null) {
                COL_VAL[s0] = newColGround(y0, y1, pieces);
            }
            return;
        }
        if (colKeyMatches(s1, bx, bz, y0, y1, skyDarken, epoch)) {
            if (COL_VAL[s1] == null) {
                COL_VAL[s1] = newColGround(y0, y1, pieces);
            }
            return;
        }
        int victim = COL_VICTIM[set] & 1;
        int slot = s0 + victim;
        COL_VICTIM[set] = (byte) (victim ^ 1);
        COL_BX[slot] = bx;
        COL_BZ[slot] = bz;
        COL_Y0[slot] = y0;
        COL_Y1[slot] = y1;
        COL_SKY[slot] = skyDarken;
        COL_EPOCH[slot] = epoch;
        COL_VAL[slot] = null;
    }

    private static ColGround newColGround(int y0, int y1, int pieces) {
        int yRange = y1 - y0 + 1;
        return new ColGround(y0, yRange, pieces,
            java.util.Arrays.copyOf(COL_SCAN_FLAGS, yRange),
            java.util.Arrays.copyOf(COL_SCAN_BRI, yRange));
    }

    private static void addFullCubePiece(List<EntityRenderState.ShadowPiece> out, float rx, float ry, float rz, float alpha) {
        if (out instanceof ShadowPieceList fast && fast.isFastMode()) {
            fast.addFullCube(rx, ry, rz, alpha);
            return;
        }
        out.add(internPiece(rx, ry, rz, alpha));
    }

    /** Emits one cached column's pieces in exact scan-loop order with only relative math. */
    static void emitColumn(List<EntityRenderState.ShadowPiece> out, EntityRenderState state,
                                   float pow, int bx, int bz, ColGround col) {
        if (col == null || col.pieces == 0) {
            return;
        }
        float rx = (float) (bx - state.x);
        float rz = (float) (bz - state.z);
        int y = col.y0;
        byte[] pieceAt = col.pieceAt;
        float[] bri = col.brightness;
        if (out instanceof ShadowPieceList fast && fast.isFastMode()) {
            for (int i = 0; i < col.yRange; i++, y++) {
                if (pieceAt[i] != 0) {
                    float dy = (float) (state.y - y);
                    fast.addFullCube(rx, (float) (y - state.y), rz, columnAlpha(pow, dy, bri[i]));
                }
            }
            return;
        }
        for (int i = 0; i < col.yRange; i++, y++) {
            if (pieceAt[i] != 0) {
                float dy = (float) (state.y - y);
                out.add(internPiece(rx, (float) (y - state.y), rz, columnAlpha(pow, dy, bri[i])));
            }
        }
    }

    /**
     * Emits every footprint column from the column cache when all of them have a promoted payload
     * for this (y0, y1, skyDarken, epoch); returns {@code false} without emitting otherwise.
     * Small footprints retain their ordered columns even if individual column slots are evicted.
     * Only a complete hit can populate a footprint. Geometry and opacity are recomputed every time.
     */
    static boolean tryEmitCachedColumns(EntityRenderState state, float pow,
                                        int x0, int x1, int y0, int y1, int z0, int z1,
                                        int skyDarken, long epoch) {
        int count = (x1 - x0 + 1) * (z1 - z0 + 1);
        boolean small = count > 0 && count <= COL_FOOTPRINT_MAX;
        int index = (mixColKey(x0, z0, y0, y1, skyDarken) ^ x1 * 31 ^ z1) & (FOOTPRINTS.length - 1);
        Footprint entry = small ? FOOTPRINTS[index] : null;
        ColGround[] columns = null;
        int totalPieces = 0;
        if (entry != null && entry.matches(x0, x1, y0, y1, z0, z1, skyDarken, epoch)) {
            columns = entry.columns;
            totalPieces = entry.pieces;
        } else {
            int filled = 0;
            for (int z = z0; z <= z1; z++) {
                for (int x = x0; x <= x1; x++) {
                    ColGround col = lookupColumn(x, z, y0, y1, skyDarken, epoch);
                    if (col == null) {
                        Arrays.fill(COL_FOOTPRINT, 0, filled, null);
                        return false;
                    }
                    if (small) COL_FOOTPRINT[filled++] = col;
                    totalPieces += col.pieces;
                }
            }
            if (small) {
                if (entry == null) FOOTPRINTS[index] = entry = new Footprint();
                if (entry.columns == null || entry.columns.length < count) entry.columns = new ColGround[count];
                columns = entry.columns;
                System.arraycopy(COL_FOOTPRINT, 0, columns, 0, count);
                Arrays.fill(COL_FOOTPRINT, 0, count, null);
                Arrays.fill(columns, count, columns.length, null);
                entry.x0 = x0; entry.x1 = x1;
                entry.y0 = y0; entry.y1 = y1;
                entry.z0 = z0; entry.z1 = z1;
                entry.sky = skyDarken;
                entry.epoch = epoch;
                entry.pieces = totalPieces;
            }
        }
        List<EntityRenderState.ShadowPiece> out = state.shadowPieces;
        if (totalPieces > 0) {
            if (out instanceof ShadowPieceList fast && fast.isFastMode()) {
                fast.ensureFastCapacity(fast.fastSize() + totalPieces);
            } else if (out instanceof ArrayList<?> al) {
                al.ensureCapacity(Math.max(16, out.size() + totalPieces));
            }
        }
        int idx = 0;
        for (int z = z0; z <= z1; z++) {
            for (int x = x0; x <= x1; x++) {
                ColGround col = columns != null ? columns[idx++] : lookupColumn(x, z, y0, y1, skyDarken, epoch);
                emitColumn(out, state, pow, x, z, col);
            }
        }
        return true;
    }

    /**
     * Camera-distance-independent whole-entity shadow geometry cache + fast static ground path.
     *
     * <p>Returns {@code true} if all candidate blocks in {@code [x0..x1] x [y0..y1] x [z0..z1]}
     * were handled via verified static full-cube/invisible ground blocks (either from the geometry
     * cache or computed inline), or {@code false} (after clearing {@code state.shadowPieces}) when
     * any block has a custom/dynamic shape so vanilla's exact loop executes untouched.
     */
    public static boolean tryExtractWholeShadow(
        EntityRenderState state,
        Level level,
        float radius,
        float pow,
        int x0, int x1, int y0, int y1, int z0, int z1
    ) {
        if (x0 > x1 || y0 > y1 || z0 > z1) {
            return true;
        }
        Minecraft mc = Minecraft.getInstance();
        if (!EphemeraCommon.config().entityRendererDirectCache || level != mc.level || !mc.isSameThread()) {
            return false;
        }
        ClientLevel clientLevel = (ClientLevel) level;
        syncLevel(clientLevel);

        long xBits = Double.doubleToRawLongBits(state.x);
        long yBits = Double.doubleToRawLongBits(state.y);
        long zBits = Double.doubleToRawLongBits(state.z);
        int radBits = Float.floatToRawIntBits(radius);
        int skyDarken = clientLevel.getSkyDarken();
        long epoch = combinedEpoch;

        int set = mixGeomKey(xBits, yBits, zBits, radBits, y0, y1) & GEOM_SET_MASK;
        int s0 = set << 1;
        int s1 = s0 + 1;
        int matchedSlot = -1;
        if (GEOM_EPOCH[s0] == epoch && GEOM_X[s0] == xBits && GEOM_Y[s0] == yBits && GEOM_Z[s0] == zBits
                && GEOM_RAD[s0] == radBits && GEOM_Y0[s0] == y0 && GEOM_Y1[s0] == y1 && GEOM_SKY[s0] == skyDarken) {
            matchedSlot = s0;
            GEOM_VICTIM[set] = 1;
        } else if (GEOM_EPOCH[s1] == epoch && GEOM_X[s1] == xBits && GEOM_Y[s1] == yBits && GEOM_Z[s1] == zBits
                && GEOM_RAD[s1] == radBits && GEOM_Y0[s1] == y0 && GEOM_Y1[s1] == y1 && GEOM_SKY[s1] == skyDarken) {
            matchedSlot = s1;
            GEOM_VICTIM[set] = 0;
        }

        if (matchedSlot >= 0) {
            ShadowGeom geom = GEOM_VAL[matchedSlot];
            if (geom != null) {
                emitFromGeom(state.shadowPieces, geom, pow);
                return true;
            }
        }

        // Moving-entity column fast path: skip column caching on frame-2 stationary promotion
        // (matchedSlot >= 0) so stationary entities don't double-allocate both ColGround and ShadowGeom.
        boolean colCacheable = matchedSlot < 0 && y1 - y0 < COL_MAX_Y;
        List<EntityRenderState.ShadowPiece> out = state.shadowPieces;
        if (colCacheable && tryEmitCachedColumns(state, pow, x0, x1, y0, y1, z0, z1, skyDarken, epoch)) {
            return true;
        }

        // Cache miss (or 2nd-hit promotion): scan in exact vanilla z -> x -> y loop order.
        long tStamp = shadowTerrainEpoch;
        DimensionType dimType = clientLevel.dimensionType();
        int count = 0;
        boolean canPromote = true;
        int cachedChunkX = Integer.MIN_VALUE;
        int cachedChunkZ = Integer.MIN_VALUE;
        ChunkAccess chunk = null;
        // Upper bound of emitted pieces; one capacity growth covers oversized groups instead of
        // ArrayList.grow reallocations streaming past the 16-piece scratch (JFR: 36 MB).
        int footprintCells = (x1 - x0 + 1) * (z1 - z0 + 1) * (y1 - y0 + 1);

        for (int z = z0; z <= z1; z++) {
            int cz = SectionPos.blockToSectionCoord(z);
            for (int x = x0; x <= x1; x++) {
                int cx = SectionPos.blockToSectionCoord(x);
                if (cx != cachedChunkX || cz != cachedChunkZ) {
                    chunk = clientLevel.getChunk(cx, cz);
                    cachedChunkX = cx;
                    cachedChunkZ = cz;
                }
                int colPieces = 0;
                for (int y = y0; y <= y1; y++) {
                    int by = y - 1;
                    long surface = CACHE.get(x, by, z, tStamp);
                    if (surface == ShadowGroundCacheCore.MISS) {
                        BELOW.set(x, by, z);
                        BlockState ground = chunk.getBlockState(BELOW);
                        surface = FALLBACK;
                        if (!ground.getBlock().hasDynamicShape() && !ground.hasOffsetFunction()) {
                            if (ground.getRenderShape() == RenderShape.INVISIBLE) {
                                surface = INVISIBLE;
                            } else if (ground.isCollisionShapeFullBlock(chunk, BELOW)
                                    && ground.getShape(chunk, BELOW) == Shapes.block()) {
                                surface = FULL_CUBE;
                            }
                        }
                        CACHE.put(x, by, z, tStamp, surface);
                    }
                    if (surface == FALLBACK) {
                        out.clear();
                        return false;
                    }
                    if (surface == INVISIBLE) {
                        if (colCacheable) COL_SCAN_FLAGS[y - y0] = 0;
                        continue;
                    }
                    PROBE_POS.set(x, y, z);
                    int light = cachedBrightness(clientLevel, PROBE_POS, x, y, z, skyDarken, epoch);
                    if (light > 3) {
                        float dy = (float) (state.y - y);
                        float brightness = Lightmap.getBrightness(dimType, light);
                        float alpha = columnAlpha(pow, dy, brightness);
                        float rx = (float) (x - state.x);
                        float ry = (float) (y - state.y);
                        float rz = (float) (z - state.z);
                        if (colCacheable) {
                            COL_SCAN_FLAGS[y - y0] = 1;
                            COL_SCAN_BRI[y - y0] = brightness;
                            colPieces++;
                        }
                        if (count < MAX_GEOM_PIECES) {
                            SCRATCH_RX[count] = rx;
                            SCRATCH_RY[count] = ry;
                            SCRATCH_RZ[count] = rz;
                            SCRATCH_DY[count] = dy;
                            SCRATCH_BRI[count] = brightness;
                            count++;
                        } else {
                            if (canPromote) {
                                if (out instanceof ShadowPieceList fast && fast.isFastMode()) {
                                    fast.ensureFastCapacity(footprintCells);
                                } else if (out instanceof ArrayList<?> al) {
                                    al.ensureCapacity(footprintCells);
                                }
                                for (int k = 0; k < count; k++) {
                                    addFullCubePiece(out, SCRATCH_RX[k], SCRATCH_RY[k], SCRATCH_RZ[k],
                                        columnAlpha(pow, SCRATCH_DY[k], SCRATCH_BRI[k]));
                                }
                                canPromote = false;
                            }
                            addFullCubePiece(out, rx, ry, rz, alpha);
                        }
                    } else if (colCacheable) {
                        COL_SCAN_FLAGS[y - y0] = 0;
                    }
                }
                if (colCacheable) {
                    recordColumn(x, z, y0, y1, skyDarken, epoch, colPieces);
                }
            }
        }

        if (canPromote) {
            if (count > 0) {
                if (out instanceof ShadowPieceList fast && fast.isFastMode()) {
                    fast.ensureFastCapacity(fast.fastSize() + count);
                } else if (out instanceof ArrayList<?> al) {
                    al.ensureCapacity(out.size() + count);
                }
                for (int k = 0; k < count; k++) {
                    addFullCubePiece(out, SCRATCH_RX[k], SCRATCH_RY[k], SCRATCH_RZ[k],
                        columnAlpha(pow, SCRATCH_DY[k], SCRATCH_BRI[k]));
                }
            }
            if (matchedSlot >= 0) {
                // 2-hit promotion: only allocate geometry arrays once seen twice under the same epoch.
                GEOM_VAL[matchedSlot] = count == 0
                    ? EMPTY_GEOM
                    : new ShadowGeom(
                        count,
                        Arrays.copyOf(SCRATCH_RX, count),
                        Arrays.copyOf(SCRATCH_RY, count),
                        Arrays.copyOf(SCRATCH_RZ, count),
                        Arrays.copyOf(SCRATCH_DY, count),
                        Arrays.copyOf(SCRATCH_BRI, count)
                    );
            } else {
                int victim = GEOM_VICTIM[set] & 1;
                int slot = s0 + victim;
                GEOM_VICTIM[set] = (byte) (victim ^ 1);
                GEOM_X[slot] = xBits;
                GEOM_Y[slot] = yBits;
                GEOM_Z[slot] = zBits;
                GEOM_RAD[slot] = radBits;
                GEOM_Y0[slot] = y0;
                GEOM_Y1[slot] = y1;
                GEOM_SKY[slot] = skyDarken;
                GEOM_EPOCH[slot] = epoch;
                GEOM_VAL[slot] = null;
            }
        }
        return true;
    }

    private static void emitFromGeom(List<EntityRenderState.ShadowPiece> out, ShadowGeom geom, float pow) {
        int count = geom.count;
        if (count == 0) {
            return;
        }
        if (out instanceof ShadowPieceList fast && fast.isFastMode()) {
            fast.ensureFastCapacity(fast.fastSize() + count);
            float[] rx = geom.rx, ry = geom.ry, rz = geom.rz, dy = geom.dy, bri = geom.brightness;
            for (int i = 0; i < count; i++) {
                fast.addFullCube(rx[i], ry[i], rz[i], columnAlpha(pow, dy[i], bri[i]));
            }
            return;
        }
        if (out instanceof ArrayList<?> al) {
            al.ensureCapacity(Math.max(16, out.size() + count));
        }
        int powBits = Float.floatToRawIntBits(pow);
        EntityRenderState.ShadowPiece[] cached = geom.lastPieces;
        if (geom.lastPiecesValid && !geom.fillingPieces && cached != null && geom.lastPowBits == powBits) {
            geom.fillingPieces = true;
            try {
                for (int i = 0; i < count; i++) {
                    out.add(cached[i]);
                }
            } finally {
                geom.fillingPieces = false;
            }
            return;
        }
        float[] rx = geom.rx, ry = geom.ry, rz = geom.rz, dy = geom.dy, bri = geom.brightness;
        if (geom.fillingPieces) {
            // Reentrant invocation while filling or emitting: bypass piece reuse and emit directly.
            for (int i = 0; i < count; i++) {
                out.add(internPiece(rx[i], ry[i], rz[i], columnAlpha(pow, dy[i], bri[i])));
            }
            return;
        }
        if (cached == null) {
            cached = new EntityRenderState.ShadowPiece[count];
            geom.lastPieces = cached;
        }
        geom.lastPiecesValid = false;
        geom.fillingPieces = true;
        try {
            for (int i = 0; i < count; i++) {
                cached[i] = internPiece(rx[i], ry[i], rz[i], columnAlpha(pow, dy[i], bri[i]));
            }
            geom.lastPowBits = powBits;
            geom.lastPiecesValid = true;
            for (int i = 0; i < count; i++) {
                out.add(cached[i]);
            }
        } finally {
            geom.fillingPieces = false;
        }
    }

    private static int mixGeomKey(long xBits, long yBits, long zBits, int radBits, int y0, int y1) {
        long h = xBits * 0x9E3779B97F4A7C15L;
        h ^= Long.rotateLeft(yBits, 21) * 0xBF58476D1CE4E5B9L;
        h ^= Long.rotateLeft(zBits, 43) * 0x94D049BB133111EBL;
        h ^= ((long) radBits << 32) ^ ((long) y0 << 16) ^ y1;
        h ^= h >>> 33;
        h *= 0xFF51AFD7ED558CCDL;
        return (int) (h ^ (h >>> 33));
    }

    public static boolean extract(EntityRenderState state, Level level, float strength,
                                  BlockPos.MutableBlockPos pos, ChunkAccess chunk) {
        Minecraft mc = Minecraft.getInstance();
        if (!EphemeraCommon.config().entityRendererDirectCache || level != mc.level
                || !mc.isSameThread()) return false;
        ClientLevel clientLevel = (ClientLevel) level;
        syncLevel(clientLevel);
        int x = pos.getX(), y = pos.getY() - 1, z = pos.getZ();
        long stamp = shadowTerrainEpoch;
        long surface = CACHE.get(x, y, z, stamp);
        if (surface == ShadowGroundCacheCore.MISS) {
            BELOW.set(x, y, z);
            BlockState ground = chunk.getBlockState(BELOW);
            surface = FALLBACK;
            if (!ground.getBlock().hasDynamicShape() && !ground.hasOffsetFunction()) {
                if (ground.getRenderShape() == RenderShape.INVISIBLE) surface = INVISIBLE;
                else if (ground.isCollisionShapeFullBlock(chunk, BELOW) && ground.getShape(chunk, BELOW) == Shapes.block()) surface = FULL_CUBE;
            }
            CACHE.put(x, y, z, stamp, surface);
        }
        if (surface == FALLBACK) return false;
        if (surface == INVISIBLE) return true;
        int light = cachedBrightness(clientLevel, pos, x, pos.getY(), z, clientLevel.getSkyDarken(), combinedEpoch);
        if (light > 3) {
            float power = strength - (float) (state.y - pos.getY()) * .5f;
            float alpha = Math.clamp(power * .5f * Lightmap.getBrightness(level.dimensionType(), light), 0, 1);
            float rx = (float) (x - state.x);
            float ry = (float) (pos.getY() - state.y);
            float rz = (float) (z - state.z);
            addFullCubePiece(state.shadowPieces, rx, ry, rz, alpha);
        }
        return true;
    }
}
