package com.ephemera.render.culling;

import com.ephemera.visuals.IrisCompatService;
import com.ephemera.EphemeraCommon;
import com.ephemera.core.config.EphemeraConfig;
import com.ephemera.core.culling.LeafCullingPolicy;
import com.ephemera.mixin.client.particle.FrustumAccessor;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.decoration.painting.Painting;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4fc;

public final class BlockStateCullingManager {
    private static final Direction[] DIRECTIONS = Direction.values();
    private static final class LeafScratch {
        final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        BlockAndTintGetter compilerRegion;
        BlockAndTintGetter depthWorld;
        int depthX, depthY, depthZ, depthLimit, depthMask;
    }

    private static final ThreadLocal<LeafScratch> LEAF_SCRATCH = ThreadLocal.withInitial(LeafScratch::new);
    private BlockStateCullingManager() { }

    public static void beginCompilerLeafCulling(BlockAndTintGetter region) {
        LeafScratch scratch = LEAF_SCRATCH.get();
        scratch.compilerRegion = region;
        scratch.depthWorld = null;
    }

    public static void endCompilerLeafCulling() {
        LeafScratch scratch = LEAF_SCRATCH.get();
        scratch.compilerRegion = null;
        scratch.depthWorld = null;
    }

    public static boolean isCompilerHandlingCheckSurrounding(BlockAndTintGetter world) {
        if (world == null || LEAF_SCRATCH.get().compilerRegion != world) {
            return false;
        }
        EphemeraConfig cfg = EphemeraCommon.config();
        return cfg.blockStateCulling && cfg.leavesCullingMode == EphemeraConfig.LeavesCullingMode.CHECK_SURROUNDING;
    }

    /** Whole-block leaf culling for CHECK_SURROUNDING (all 6 neighbors opaque solid) and single-pass DEPTH mask. */
    public static boolean enclosedLeaf(BlockAndTintGetter world, BlockPos pos, BlockState state) {
        EphemeraConfig cfg = EphemeraCommon.config();
        if (!cfg.blockStateCulling || cfg.leavesCullingMode == null || cfg.leavesCullingMode == EphemeraConfig.LeavesCullingMode.OFF
                || !(state.getBlock() instanceof LeavesBlock) || state.hasOffsetFunction()) return false;
        LeafCullingPolicy.Mode mode = toPolicyMode(cfg.leavesCullingMode);
        if (mode == LeafCullingPolicy.Mode.FAST_OPAQUE) return false;
        LeafScratch ls = LEAF_SCRATCH.get();
        BlockPos.MutableBlockPos scratch = ls.pos;
        if (mode == LeafCullingPolicy.Mode.DEPTH) {
            // Single-pass 6-bit depth mask: skip entire leaf if all 6 faces are covered, otherwise
            // memoize the per-direction bits so ModelBlockRenderer.shouldRenderFace avoids re-walking
            // the same 6 neighbor rays immediately afterwards.
            int depth = LeafCullingPolicy.clampDepth(cfg.leavesCullingDepth);
            int x = pos.getX(), y = pos.getY(), z = pos.getZ();
            int coveredMask = 0;
            for (Direction direction : DIRECTIONS) {
                if (leafDirectionCovered(world, x, y, z, direction, depth, scratch)) {
                    coveredMask |= 1 << direction.get3DDataValue();
                }
            }
            if (coveredMask == 0x3F) {
                ls.depthWorld = null;
                return true;
            }
            if (ls.compilerRegion == world) {
                ls.depthWorld = world;
                ls.depthX = x;
                ls.depthY = y;
                ls.depthZ = z;
                ls.depthLimit = depth;
                ls.depthMask = coveredMask;
            }
            return false;
        }
        int mask = 0;
        for (Direction direction : DIRECTIONS) {
            scratch.set(pos.getX() + direction.getStepX(),
                    pos.getY() + direction.getStepY(), pos.getZ() + direction.getStepZ());
            BlockState neighbor = world.getBlockState(scratch);
            if (isFullOpaqueBlock(neighbor)) mask |= 1 << direction.get3DDataValue();
        }
        return LeafCullingPolicy.skip(mode, false, false, mask, 1, 1);
    }

    /**
     * Per-face leaf depth culling called from {@code ModelBlockRenderer.shouldRenderFace}: skips
     * an interior leaf quad when {@code leavesCullingDepth} consecutive blocks in {@code direction}
     * are continuous leaves (or terminate in an opaque solid block), keeping outer tree shells lush.
     */
    public static boolean cullLeafFace(BlockAndTintGetter world, BlockState state, Direction direction, BlockPos neighborPos) {
        EphemeraConfig cfg = EphemeraCommon.config();
        if (!cfg.blockStateCulling || cfg.leavesCullingMode != EphemeraConfig.LeavesCullingMode.DEPTH
                || !(state.getBlock() instanceof LeavesBlock) || state.hasOffsetFunction()) {
            return false;
        }
        int depth = LeafCullingPolicy.clampDepth(cfg.leavesCullingDepth);
        int nx = neighborPos.getX(), ny = neighborPos.getY(), nz = neighborPos.getZ();
        int sx = direction.getStepX(), sy = direction.getStepY(), sz = direction.getStepZ();
        int lx = nx - sx, ly = ny - sy, lz = nz - sz;
        LeafScratch ls = LEAF_SCRATCH.get();
        if (ls.depthWorld == world && ls.depthX == lx && ls.depthY == ly && ls.depthZ == lz && ls.depthLimit == depth) {
            return (ls.depthMask & (1 << direction.get3DDataValue())) != 0;
        }
        BlockPos.MutableBlockPos scratch = ls.pos;
        int limit = Math.min(depth, lookaheadLimit(lx, ly, lz, direction));
        int cover = 0;
        for (int i = 0; i < limit; i++) {
            scratch.set(nx + sx * i, ny + sy * i, nz + sz * i);
            BlockState ahead = world.getBlockState(scratch);
            if (isFullOpaqueBlock(ahead)) {
                return LeafCullingPolicy.skipFace(LeafCullingPolicy.Mode.DEPTH, true, cover, depth);
            }
            if (!(ahead.getBlock() instanceof LeavesBlock) || ahead.hasOffsetFunction()) {
                return false;
            }
            cover++;
        }
        return LeafCullingPolicy.skipFace(LeafCullingPolicy.Mode.DEPTH, false, cover, depth);
    }

    private static boolean leafDirectionCovered(BlockAndTintGetter world, int x, int y, int z,
                                                Direction direction, int depth, BlockPos.MutableBlockPos scratch) {
        int sx = direction.getStepX(), sy = direction.getStepY(), sz = direction.getStepZ();
        int limit = Math.min(depth, lookaheadLimit(x, y, z, direction));
        for (int d = 1; d <= limit; d++) {
            scratch.set(x + sx * d, y + sy * d, z + sz * d);
            BlockState ahead = world.getBlockState(scratch);
            if (isFullOpaqueBlock(ahead)) return true;
            if (!(ahead.getBlock() instanceof LeavesBlock) || ahead.hasOffsetFunction()) return false;
        }
        // Cover cut short by the section clamp is unproven: keep the face.
        return limit >= depth;
    }

    /**
     * Farthest block (along {@code direction}) the leaf at {@code (x, y, z)} may inspect. Vanilla only
     * re-meshes the ±1 neighbor sections of a changed block, so looking more than one block past this
     * leaf's section boundary would keep a culled face stale when that far leaf is broken.
     */
    static int lookaheadLimit(int x, int y, int z, Direction direction) {
        return switch (direction.getAxis()) {
            case X -> sectionLookahead(x, direction.getStepX());
            case Y -> sectionLookahead(y, direction.getStepY());
            case Z -> sectionLookahead(z, direction.getStepZ());
        };
    }

    /** Blocks left in {@code coord}'s 16-block section toward {@code step}, plus one past the boundary. */
    static int sectionLookahead(int coord, int step) {
        int local = coord & 15;
        return step > 0 ? 16 - local : local + 1;
    }

    private static boolean isFullOpaqueBlock(BlockState state) {
        return state.isSolidRender() && state.canOcclude()
                && !state.getBlock().hasDynamicShape() && !state.hasOffsetFunction();
    }

    private static LeafCullingPolicy.Mode toPolicyMode(EphemeraConfig.LeavesCullingMode mode) {
        return switch (mode) {
            case OFF -> LeafCullingPolicy.Mode.OFF;
            case CHECK_SURROUNDING -> LeafCullingPolicy.Mode.CHECK_SURROUNDING;
            case DEPTH -> LeafCullingPolicy.Mode.DEPTH;
            case FAST_OPAQUE -> LeafCullingPolicy.Mode.FAST_OPAQUE;
        };
    }
    public static boolean opaqueLeafFace(boolean cutout, BlockState neighbor) {
        EphemeraConfig cfg = EphemeraCommon.config();
        return cfg.blockStateCulling && cfg.leavesCullingMode == EphemeraConfig.LeavesCullingMode.FAST_OPAQUE
                && LeafCullingPolicy.skip(LeafCullingPolicy.Mode.FAST_OPAQUE, !cutout,
                neighbor.getBlock() instanceof LeavesBlock, 0, 0, 1);
    }
    public static boolean textFacingAway(Matrix4fc pose) {
        if (!EphemeraCommon.config().blockStateCulling || !EphemeraCommon.config().signTextBackfaceCulling) return false;
        double nx = pose.m20(), ny = pose.m21(), nz = pose.m22();
        double length = Math.sqrt(nx * nx + ny * ny + nz * nz);
        double dot = -pose.m30() * nx - pose.m31() * ny - pose.m32() * nz;
        return Double.isFinite(dot) && length > 0 && dot < -.125 * length
                && !IrisCompatService.INSTANCE.renderingShadowPass();
    }
    public static boolean decorationHidden(Entity entity) {
        EphemeraConfig cfg = EphemeraCommon.config();
        if (!cfg.blockStateCulling || EntityOcclusionManager.excluded(entity)) return false;
        Direction facing;
        if (entity instanceof ItemFrame frame && cfg.itemFrameCulling) facing = frame.getDirection();
        else if (entity instanceof Painting painting && cfg.paintingBackfaceCulling) facing = painting.getDirection();
        else return false;
        if (IrisCompatService.INSTANCE.renderingShadowPass()) return false;
        Camera camera = Minecraft.getInstance().gameRenderer.mainCamera();
        // A decoration has a real back and edges. Back-facing alone is never enough to hide it.
        double dot = (camera.position().x - entity.getX()) * facing.getStepX()
                + (camera.position().y - entity.getY()) * facing.getStepY()
                + (camera.position().z - entity.getZ()) * facing.getStepZ();
        if (dot >= -.25) return false;
        AABB box = entity.getBoundingBox();
        return EntityOcclusionManager.boxOccluded(box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ);
    }
    public static boolean weatherHidden(int x, int bottom, int top, int z) {
        if (!EphemeraCommon.config().blockStateCulling || !EphemeraCommon.config().weatherCulling) return false;
        var frustum = EntityOcclusionManager.frustum();
        if (frustum != null) {
            int result = ((FrustumAccessor) frustum).ephemera$cube(x - 1, bottom - 1, z - 1, x + 2, top + 1, z + 2);
            if (result != -1 && result != -2) return true;
        }
        return EntityOcclusionManager.boxOccluded(x - 1, bottom - 1, z - 1, x + 2, top + 1, z + 2);
    }
    public static Direction[] cloudDirections() {
        return EphemeraCommon.config().blockStateCulling && EphemeraCommon.config().cloudFaceCulling ? DIRECTIONS : Direction.values();
    }
}
