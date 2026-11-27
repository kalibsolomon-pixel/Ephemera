package com.ephemera.render.culling;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.culling.ShadowGroundCacheCore;
import com.ephemera.core.culling.ShadowPieceHash;
import java.util.Arrays;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.Lightmap;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.world.phys.AABB;

/**
 * Caches static invisible/full-cube ground blocks and reuses pixel-exact immutable
 * {@link EntityRenderState.ShadowPiece} records across frames.
 *
 * <p>Keys on {@code Mth.floor(alpha * 255f)} (exact precision consumed by {@code ARGB.white} in
 * both vanilla {@code ShadowFeatureRenderer} and {@code FastShadowWriter}) with a full-avalanche
 * 2-way set-associative table so symmetric {@code ±0.5f} corners and moving cameras do not thrash.
 */
public final class FastShadowCache {
    private static final ShadowGroundCacheCore CACHE = new ShadowGroundCacheCore(4096);
    private static final int PIECE_SETS = 2048;
    private static final int PIECE_SET_MASK = PIECE_SETS - 1;
    private static final int PIECE_SLOTS = PIECE_SETS * 2;
    private static final int[] PIECE_RX = new int[PIECE_SLOTS];
    private static final int[] PIECE_RY = new int[PIECE_SLOTS];
    private static final int[] PIECE_RZ = new int[PIECE_SLOTS];
    private static final int[] PIECE_ALPHA_BYTE = new int[PIECE_SLOTS];
    private static final EntityRenderState.ShadowPiece[] PIECE_VAL = new EntityRenderState.ShadowPiece[PIECE_SLOTS];
    private static final byte[] PIECE_VICTIM = new byte[PIECE_SETS];
    private static final BlockPos.MutableBlockPos BELOW = new BlockPos.MutableBlockPos();
    private static final long FULL_CUBE = 1, INVISIBLE = 2, FALLBACK = 3;
    private static final AABB UNIT_BOUNDS = new AABB(0, 0, 0, 1, 1, 1);

    static {
        Arrays.fill(PIECE_ALPHA_BYTE, -1);
    }

    private FastShadowCache() { }

    public static void invalidate() {
        CACHE.clear();
        Arrays.fill(PIECE_VAL, null);
        Arrays.fill(PIECE_ALPHA_BYTE, -1);
    }

    public static AABB bounds(VoxelShape shape) {
        return EphemeraCommon.config().entityRendererDirectCache && shape == Shapes.block() ? UNIT_BOUNDS : shape.bounds();
    }

    public static AABB cachedFullCubeBounds(VoxelShape shape) {
        return EphemeraCommon.config().entityRendererDirectCache && shape == Shapes.block() ? UNIT_BOUNDS : null;
    }

    public static boolean extract(EntityRenderState state, Level level, float strength,
                                  BlockPos.MutableBlockPos pos, ChunkAccess chunk) {
        if (!EphemeraCommon.config().entityRendererDirectCache || level != Minecraft.getInstance().level
                || !Minecraft.getInstance().isSameThread()) return false;
        int x = pos.getX(), y = pos.getY() - 1, z = pos.getZ();
        long stamp = EntityOcclusionManager.terrainStamp();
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
        int light = level.getMaxLocalRawBrightness(pos);
        if (light > 3) {
            float power = strength - (float) (state.y - pos.getY()) * .5f;
            float alpha = Mth.clamp(power * .5f * Lightmap.getBrightness(level.dimensionType(), light), 0, 1);
            float rx = (float) (x - state.x);
            float ry = (float) (pos.getY() - state.y);
            float rz = (float) (z - state.z);
            int ix = Float.floatToRawIntBits(rx);
            int iy = Float.floatToRawIntBits(ry);
            int iz = Float.floatToRawIntBits(rz);
            int alphaByte = Mth.floor(alpha * 255.0f);
            int set = ShadowPieceHash.mix(ix, iy, iz, alphaByte) & PIECE_SET_MASK;
            int s0 = set << 1;
            int s1 = s0 + 1;

            EntityRenderState.ShadowPiece piece;
            if (PIECE_RX[s0] == ix && PIECE_RY[s0] == iy && PIECE_RZ[s0] == iz && PIECE_ALPHA_BYTE[s0] == alphaByte) {
                piece = PIECE_VAL[s0];
                if (piece == null) {
                    // 2-hit promotion filter keeps moving mobs purely young-gen.
                    piece = new EntityRenderState.ShadowPiece(rx, ry, rz, Shapes.block(), alpha);
                    PIECE_VAL[s0] = piece;
                }
                PIECE_VICTIM[set] = 1;
            } else if (PIECE_RX[s1] == ix && PIECE_RY[s1] == iy && PIECE_RZ[s1] == iz && PIECE_ALPHA_BYTE[s1] == alphaByte) {
                piece = PIECE_VAL[s1];
                if (piece == null) {
                    piece = new EntityRenderState.ShadowPiece(rx, ry, rz, Shapes.block(), alpha);
                    PIECE_VAL[s1] = piece;
                }
                PIECE_VICTIM[set] = 0;
            } else {
                int victim = PIECE_VICTIM[set] & 1;
                int slot = s0 + victim;
                PIECE_VICTIM[set] = (byte) (victim ^ 1);
                PIECE_RX[slot] = ix;
                PIECE_RY[slot] = iy;
                PIECE_RZ[slot] = iz;
                PIECE_ALPHA_BYTE[slot] = alphaByte;
                PIECE_VAL[slot] = null;
                piece = new EntityRenderState.ShadowPiece(rx, ry, rz, Shapes.block(), alpha);
            }
            state.shadowPieces.add(piece);
        }
        return true;
    }
}
