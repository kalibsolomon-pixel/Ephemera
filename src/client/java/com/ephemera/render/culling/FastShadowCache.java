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

        // Cache miss (or 2nd-hit promotion): scan in exact vanilla z -> x -> y loop order.
        long tStamp = shadowTerrainEpoch;
        DimensionType dimType = clientLevel.dimensionType();
        int count = 0;
        boolean canPromote = true;
        int cachedChunkX = Integer.MIN_VALUE;
        int cachedChunkZ = Integer.MIN_VALUE;
        ChunkAccess chunk = null;
        List<EntityRenderState.ShadowPiece> out = state.shadowPieces;

        for (int z = z0; z <= z1; z++) {
            int cz = SectionPos.blockToSectionCoord(z);
            for (int x = x0; x <= x1; x++) {
                int cx = SectionPos.blockToSectionCoord(x);
                if (cx != cachedChunkX || cz != cachedChunkZ) {
                    chunk = clientLevel.getChunk(cx, cz);
                    cachedChunkX = cx;
                    cachedChunkZ = cz;
                }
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
                        continue;
                    }
                    PROBE_POS.set(x, y, z);
                    int light = cachedBrightness(clientLevel, PROBE_POS, x, y, z, skyDarken, epoch);
                    if (light > 3) {
                        float dy = (float) (state.y - y);
                        float brightness = Lightmap.getBrightness(dimType, light);
                        float power = pow - dy * 0.5f;
                        float alpha = Mth.clamp(power * 0.5f * brightness, 0.0f, 1.0f);
                        float rx = (float) (x - state.x);
                        float ry = (float) (y - state.y);
                        float rz = (float) (z - state.z);
                        if (count < MAX_GEOM_PIECES) {
                            SCRATCH_RX[count] = rx;
                            SCRATCH_RY[count] = ry;
                            SCRATCH_RZ[count] = rz;
                            SCRATCH_DY[count] = dy;
                            SCRATCH_BRI[count] = brightness;
                            count++;
                        } else {
                            if (canPromote) {
                                if (out instanceof ArrayList<?> al) {
                                    al.ensureCapacity(count + 4);
                                }
                                for (int k = 0; k < count; k++) {
                                    float a = Mth.clamp((pow - SCRATCH_DY[k] * 0.5f) * 0.5f * SCRATCH_BRI[k], 0.0f, 1.0f);
                                    out.add(internPiece(SCRATCH_RX[k], SCRATCH_RY[k], SCRATCH_RZ[k], a));
                                }
                                canPromote = false;
                            }
                            out.add(internPiece(rx, ry, rz, alpha));
                        }
                    }
                }
            }
        }

        if (canPromote) {
            if (count > 0) {
                if (out instanceof ArrayList<?> al) {
                    al.ensureCapacity(count);
                }
                for (int k = 0; k < count; k++) {
                    float a = Mth.clamp((pow - SCRATCH_DY[k] * 0.5f) * 0.5f * SCRATCH_BRI[k], 0.0f, 1.0f);
                    out.add(internPiece(SCRATCH_RX[k], SCRATCH_RY[k], SCRATCH_RZ[k], a));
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
        if (out instanceof ArrayList<?> al) {
            al.ensureCapacity(count);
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
                float power = pow - dy[i] * 0.5f;
                float alpha = Mth.clamp(power * 0.5f * bri[i], 0.0f, 1.0f);
                out.add(internPiece(rx[i], ry[i], rz[i], alpha));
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
                float power = pow - dy[i] * 0.5f;
                float alpha = Mth.clamp(power * 0.5f * bri[i], 0.0f, 1.0f);
                cached[i] = internPiece(rx[i], ry[i], rz[i], alpha);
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
            float alpha = Mth.clamp(power * .5f * Lightmap.getBrightness(level.dimensionType(), light), 0, 1);
            float rx = (float) (x - state.x);
            float ry = (float) (pos.getY() - state.y);
            float rz = (float) (z - state.z);
            state.shadowPieces.add(internPiece(rx, ry, rz, alpha));
        }
        return true;
    }
}
