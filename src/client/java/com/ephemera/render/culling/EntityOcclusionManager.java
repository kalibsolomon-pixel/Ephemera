package com.ephemera.render.culling;

import com.ephemera.EphemeraCommon;
import com.ephemera.engine.common.GameNames;
import com.ephemera.core.culling.DirectMappedSweepCache;
import com.ephemera.core.culling.OpaqueLayerSweep;
import com.ephemera.core.culling.CullingBounds;
import com.ephemera.core.culling.ParticleCellOcclusion;
import com.ephemera.mixin.client.culling.EntityRendererAccessor;
import com.ephemera.platform.RenderPlatform;
import com.ephemera.mixin.client.culling.LeashDataAccessor;
import com.ephemera.mixin.client.particle.FrustumAccessor;
import com.mojang.math.Transformation;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.MobRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.monster.Guardian;
import net.minecraft.world.entity.animal.frog.Frog;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.decoration.painting.Painting;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.projectile.FishingHook;
import net.minecraft.world.level.block.entity.*;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.WallBannerBlock;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.Scoreboard;
import org.joml.Vector3fc;

/** Render-thread owner of all occlusion proofs. Unknown or unavailable data always fails open. */
public final class EntityOcclusionManager {
    private static final DirectMappedSweepCache ENTITIES = new DirectMappedSweepCache(DirectMappedSweepCache.ENTITY_SLOTS);
    private static final DirectMappedSweepCache BLOCK_ENTITIES = new DirectMappedSweepCache(DirectMappedSweepCache.BLOCK_ENTITY_SLOTS);
    private static final DirectMappedSweepCache BOX_QUERIES = new DirectMappedSweepCache(1024);
    private static final SectionBlockCache SECTIONS = new SectionBlockCache();
    private static final CullingBounds BOUNDS = new CullingBounds();
    private static final DisplayTextBounds TEXT_BOUNDS = new DisplayTextBounds();
    private static final OpaqueLayerSweep SWEEP = new OpaqueLayerSweep(EntityOcclusionManager::isOpaqueUnchecked);
    private static final ParticleCellOcclusion PARTICLES = new ParticleCellOcclusion(EntityOcclusionManager::isOpaqueUnchecked);
    private static final int MAX_SWEEP_TESTS_PER_FRAME = 1536;
    private static final int MAX_OCCLUDED_RECHECK_TESTS = 2048;
    private static final double CHUNK_INVALIDATE_RADIUS_SQ = 320.0 * 320.0;
    private static final IntOpenHashSet LEASH_HOLDERS = new IntOpenHashSet();
    private static final IntOpenHashSet PACKET_HOLDERS = new IntOpenHashSet();
    private static ClientLevel level;
    private static Scoreboard belowNameScoreboard;
    private static Objective belowNameObjective;
    private static boolean frameActive, cameraValid, entityShadowsEnabled, hasGlobalBlockEntities, framePaused;
    private static long terrainStamp = 1, sectionResetStamp = 1, frame = 1, extractFrameId = 0, now;
    private static long lastBlockInvalidatedFrame = -1L, lastTerrainBumpFrame = -1L;
    private static int lastInvSx = Integer.MIN_VALUE, lastInvSy = Integer.MIN_VALUE, lastInvSz = Integer.MIN_VALUE;
    private static double cameraX, cameraY, cameraZ;
    private static int camCellX, camCellY, camCellZ;
    private static Vec3 lastCamPos;
    private static Thread renderThread;
    private static Frustum frustum;
    private static int occludedEntities, occludedBlockEntities, visibleSections, frameSweepTests;

    static {
        PARTICLES.setFrameProbeBudget(128);
    }
    private static final ClassValue<Boolean> VANILLA_CLASS = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            return type.getName().startsWith("net.minecraft.");
        }
    };
    private static final ClassValue<Boolean> STANDARD_SHADOW = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            // Overrides with a more specific state also have a bridge for EntityRenderer's method.
            String shadowRadius = GameNames.member("getShadowRadius");
            for (Class<?> c = type; c != null && c != MobRenderer.class && c != EntityRenderer.class; c = c.getSuperclass()) {
                for (var method : c.getDeclaredMethods()) if (method.getName().equals(shadowRadius)) return false;
            }
            return true;
        }
    };
    // Positive-only single-reference caches for BlockEntityRenderer / BlockEntity (atomic ref read, zero tearing).
    private static Class<?> lastVanillaBeRendererClass;
    private static Class<?> lastVanillaBeClass;
    private EntityOcclusionManager() { }

    private static boolean isVanillaEntityRenderer(EntityRenderer<?, ?> renderer) {
        if (renderer instanceof EntityOcclusionClassFlags flags) {
            byte v = flags.ephemera$vanillaFlag();
            if (v != EntityOcclusionClassFlags.UNKNOWN) {
                return v == EntityOcclusionClassFlags.TRUE;
            }
            boolean ok = VANILLA_CLASS.get(renderer.getClass());
            flags.ephemera$setVanillaFlag(ok ? EntityOcclusionClassFlags.TRUE : EntityOcclusionClassFlags.FALSE);
            return ok;
        }
        return VANILLA_CLASS.get(renderer.getClass());
    }

    private static boolean hasStandardShadow(EntityRenderer<?, ?> renderer) {
        if (renderer instanceof EntityOcclusionClassFlags flags) {
            byte v = flags.ephemera$stdShadowFlag();
            if (v != EntityOcclusionClassFlags.UNKNOWN) {
                return v == EntityOcclusionClassFlags.TRUE;
            }
            boolean ok = STANDARD_SHADOW.get(renderer.getClass());
            flags.ephemera$setStdShadowFlag(ok ? EntityOcclusionClassFlags.TRUE : EntityOcclusionClassFlags.FALSE);
            return ok;
        }
        return STANDARD_SHADOW.get(renderer.getClass());
    }

    private static boolean isVanillaBeRenderer(BlockEntityRenderer<?, ?> renderer) {
        Class<?> cls = renderer.getClass();
        if (cls == lastVanillaBeRendererClass) return true;
        if (VANILLA_CLASS.get(cls)) {
            lastVanillaBeRendererClass = cls;
            return true;
        }
        return false;
    }

    private static boolean isVanillaBe(BlockEntity entity) {
        Class<?> cls = entity.getClass();
        if (cls == lastVanillaBeClass) return true;
        if (VANILLA_CLASS.get(cls)) {
            lastVanillaBeClass = cls;
            return true;
        }
        return false;
    }

    public static void beginFrame(Camera camera, Frustum cullFrustum) {
        Minecraft minecraft = Minecraft.getInstance();
        ClientLevel current = minecraft.level;
        if (level != current) reset(current);
        framePaused = minecraft.isPaused();
        Vec3 pos = camera.position();
        lastCamPos = pos;
        cameraX = pos.x; cameraY = pos.y; cameraZ = pos.z;
        camCellX = lower(cameraX); camCellY = lower(cameraY); camCellZ = lower(cameraZ);
        entityShadowsEnabled = minecraft.options.entityShadows().get();
        hasGlobalBlockEntities = current != null && !current.getGloballyRenderedBlockEntities().isEmpty();
        if (current != null) {
            belowNameScoreboard = current.getScoreboard();
            belowNameObjective = belowNameScoreboard.getDisplayObjective(DisplaySlot.BELOW_NAME);
        } else {
            belowNameScoreboard = null;
            belowNameObjective = null;
        }
        renderThread = Thread.currentThread();
        frustum = cullFrustum;
        frameActive = true; cameraValid = current != null;
        frame++; extractFrameId++; now = System.nanoTime();
        occludedEntities = occludedBlockEntities = frameSweepTests = 0;
        SECTIONS.releaseSections();
    }
    public static boolean isFramePaused() {
        return framePaused;
    }
    public static long currentFrameId() {
        return extractFrameId;
    }
    public static long frameTimeNs() {
        return frameActive ? now : System.nanoTime();
    }
    public static void endFrame(int renderedSections) {
        visibleSections = renderedSections;
        frameActive = false; frame++; SECTIONS.releaseSections(); ParticleCullingManager.endFrame();
    }
    private static void releaseSection() { SECTIONS.releaseSections(); }
    public static boolean isOcclusionOpaque(BlockState state) {
        return state != null && state.isSolidRender() && state.canOcclude()
                && !state.getBlock().hasDynamicShape() && !state.hasOffsetFunction();
    }
    public static boolean sameOcclusionOpacity(BlockState a, BlockState b) {
        return a == b || isOcclusionOpaque(a) == isOcclusionOpaque(b);
    }
    public static void sectionChanged(int sx, int sy, int sz) {
        long curFrame = frame;
        if (curFrame == lastBlockInvalidatedFrame && sx == lastInvSx && sy == lastInvSy && sz == lastInvSz) {
            return;
        }
        lastBlockInvalidatedFrame = curFrame;
        lastInvSx = sx;
        lastInvSy = sy;
        lastInvSz = sz;
        SECTIONS.invalidateSection(sx, sy, sz);
        if (lastTerrainBumpFrame != curFrame) {
            if (!cameraValid) {
                lastTerrainBumpFrame = curFrame;
                terrainStamp++;
                return;
            }
            double dx = (sx * 16.0 + 8.0) - cameraX;
            double dz = (sz * 16.0 + 8.0) - cameraZ;
            if (dx * dx + dz * dz <= CHUNK_INVALIDATE_RADIUS_SQ) {
                lastTerrainBumpFrame = curFrame;
                terrainStamp++;
            }
        }
    }
    public static void blockChanged(int x, int y, int z) {
        sectionChanged(x >> 4, y >> 4, z >> 4);
    }
    public static void chunkChanged(int cx, int cz) {
        SECTIONS.invalidateColumn(cx, cz);
        if (!cameraValid) {
            terrainStamp++;
            return;
        }
        double dx = (cx * 16.0 + 8.0) - cameraX;
        double dz = (cz * 16.0 + 8.0) - cameraZ;
        if (dx * dx + dz * dz <= CHUNK_INVALIDATE_RADIUS_SQ) {
            terrainStamp++;
        }
    }
    public static void terrainChanged() {
        terrainStamp++;
        sectionResetStamp++;
        SECTIONS.clear();
        // Every mutation invalidates the geometry proof, including cached visible results.
        ParticleCullingManager.invalidateLight();
    }
    public static void reset(ClientLevel current) {
        level = current; belowNameScoreboard = null; belowNameObjective = null;
        cameraValid = false; frustum = null; frameActive = false; lastCamPos = null;
        hasGlobalBlockEntities = false;
        lastBlockInvalidatedFrame = -1L; lastTerrainBumpFrame = -1L;
        lastInvSx = lastInvSy = lastInvSz = Integer.MIN_VALUE;
        terrainChanged(); ENTITIES.clear(); BLOCK_ENTITIES.clear(); BOX_QUERIES.clear();
        RenderPlatform.onLevelReset();
        LEASH_HOLDERS.clear(); PACKET_HOLDERS.clear();
        lastVanillaBeRendererClass = null; lastVanillaBeClass = null;
        occludedEntities = occludedBlockEntities = visibleSections = 0;
    }
    // Advances on every ClientLevel.tickEntities and on intervening team/mount/score packets.
    private static long exclusionEpoch;

    public static void invalidateExclusions() { exclusionEpoch++; }

    public static void trackLeashes(ClientLevel current) {
        invalidateExclusions();
        LEASH_HOLDERS.clear();
        if (!EphemeraCommon.config().entityOcclusionCulling && !EphemeraCommon.config().blockStateCulling) {
            PACKET_HOLDERS.clear(); return;
        }
        LEASH_HOLDERS.addAll(PACKET_HOLDERS);
        PACKET_HOLDERS.clear();
        for (Entity entity : current.entitiesForRendering()) {
            if (entity instanceof Leashable leashable && leashable.getLeashData() != null) {
                Leashable.LeashData data = leashable.getLeashData();
                if (data.leashHolder != null) LEASH_HOLDERS.add(data.leashHolder.getId());
                else {
                    int holder = ((LeashDataAccessor) (Object) data).ephemera$delayedHolder();
                    if (holder != 0) LEASH_HOLDERS.add(holder);
                }
            }
        }
    }
    public static void leashPacket(int holder) {
        if (holder != 0) { LEASH_HOLDERS.add(holder); PACKET_HOLDERS.add(holder); }
    }
    public static int stableExclusionFlags(Entity entity) {
        int bits = entity instanceof FishingHook || entity instanceof EnderDragon || entity instanceof WitherBoss
                || entity instanceof Guardian || entity instanceof Frog ? 1 : 0;
        if (entity.isPassenger()) bits |= 2;
        if (entity.isVehicle()) bits |= 4;
        return bits;
    }

    public static boolean excluded(Entity entity) {
        // Order cheap field/type checks before SynchedEntityData lookups.
        // Note: CustomName without CustomNameVisible only shows on direct crosshair hit, which is
        // impossible when occluded behind an opaque wall; entity.shouldShowName() checks visibility.
        boolean fixed = entity instanceof EntityVisibilityCache cache
                ? cache.ephemera$excluded(exclusionEpoch) : stableExclusionFlags(entity) != 0;
        return fixed
                || (!LEASH_HOLDERS.isEmpty() && LEASH_HOLDERS.contains(entity.getId()))
                || (entity instanceof Leashable leashable && leashable.getLeashData() != null)
                || entity.shouldShowName() || entity.isCurrentlyGlowing()
                || entity.getTeam() != null || hasBelowNameDisplay(entity);
    }

    /** Allocation-free equivalent of {@code entity.belowNameDisplay() != null}. */
    private static boolean hasBelowNameDisplay(Entity entity) {
        if (frameActive && entity.level() == level) {
            Objective obj = belowNameObjective;
            return obj != null && belowNameScoreboard.getPlayerScoreInfo(entity, obj) != null;
        }
        Scoreboard sb = entity.level().getScoreboard();
        Objective obj = sb.getDisplayObjective(DisplaySlot.BELOW_NAME);
        return obj != null && sb.getPlayerScoreInfo(entity, obj) != null;
    }
    public static boolean cullEntity(Entity entity, EntityRenderer<?, ?> renderer) {
        return cullEntity(entity, renderer, null);
    }

    public static boolean cullEntity(Entity entity, EntityRenderer<?, ?> renderer, AABB currentBounds) {
        if (!EphemeraCommon.config().entityOcclusionCulling || !ready() || entity.level() != level) return false;
        boolean isDisplay = entity instanceof Display;
        if (!isDisplay && !(entity instanceof Mob || entity instanceof ArmorStand
                || entity instanceof ItemEntity || entity instanceof ItemFrame
                || entity instanceof Painting || entity instanceof FallingBlockEntity)) {
            return false;
        }
        EntitySweepMemo memo = frameActive && entity instanceof EntityVisibilityCache access
                ? access.ephemera$sweepMemo() : null;
        long block = memo == null ? 0 : entity.blockPosition().asLong();
        boolean hit = memo != null && memo.matches(exclusionEpoch, terrainStamp, block, camCellX, camCellY, camCellZ);
        // Returning visible is safe even if a name, leash, team or renderer changed mid-tick.
        if (hit && memo.visible()) return false;
        boolean shadowsOn = frameActive ? entityShadowsEnabled : Minecraft.getInstance().options.entityShadows().get();
        if (excluded(entity) || !isVanillaEntityRenderer(renderer)) return false;
        // Between 20 Hz ticks (and intervening team/leash/entity-data/attribute packets which bump
        // exclusionEpoch), an already-proven occluded non-Display entity with identical live
        // coordinates, bounding dimensions, and shadow setting skips bounds quantization + sweep.
        if (hit && !isDisplay
                && memo.matchesExactHidden(entity.getX(), entity.getY(), entity.getZ(),
                    entity.xOld, entity.yOld, entity.zOld,
                    entity.getBbWidth(), entity.getBbHeight(), shadowsOn)) {
            occludedEntities++;
            return true;
        }
        double minX, minY, minZ, maxX, maxY, maxZ;
        if (isDisplay) {
            Display display = (Display) entity;
            if (display instanceof Display.TextDisplay textDisplay
                    && (textDisplay.getFlags() & Display.TextDisplay.FLAG_SEE_THROUGH) != 0) {
                return false;
            }
            if (display.affectedByCulling()) {
                AABB box = currentBounds != null ? currentBounds : RenderPlatform.cullingBox(renderer, entity);
                minX = box.minX; minY = box.minY; minZ = box.minZ;
                maxX = box.maxX; maxY = box.maxY; maxZ = box.maxZ;
            } else if (display instanceof Display.TextDisplay textDisplay) {
                // Server plugins frequently spawn TextDisplay holograms with default width=0, height=0.
                // Derive an un-clamped conservative visual box from both interpolation endpoints,
                // line count/width, and rotation envelope; line 342 fails open whenever the box > 8 blocks.
                Display.RenderState rs = display.renderState();
                Display.TextDisplay.TextRenderState trs = textDisplay.textRenderState();
                if (rs == null || trs == null) return false;
                if ((trs.flags() & Display.TextDisplay.FLAG_SEE_THROUGH) != 0) return false;
                Transformation t0 = rs.transformation().get(0.0f);
                Transformation t1 = rs.transformation().get(1.0f);
                Vector3fc s0 = t0.scale(), s1 = t1.scale();
                Vector3fc tr0 = t0.translation(), tr1 = t1.translation();
                float maxScale = Math.max(
                    Math.max(Math.abs(s0.x()), Math.max(Math.abs(s0.y()), Math.abs(s0.z()))),
                    Math.max(Math.abs(s1.x()), Math.max(Math.abs(s1.y()), Math.abs(s1.z())))
                );
                if (!Float.isFinite(maxScale) || maxScale <= 0f || maxScale > 2.0f
                        || !Float.isFinite(tr0.x()) || !Float.isFinite(tr0.y()) || !Float.isFinite(tr0.z())
                        || !Float.isFinite(tr1.x()) || !Float.isFinite(tr1.y()) || !Float.isFinite(tr1.z())
                        || Math.abs(tr0.x()) > 2.0f || Math.abs(tr0.y()) > 2.0f || Math.abs(tr0.z()) > 2.0f
                        || Math.abs(tr1.x()) > 2.0f || Math.abs(tr1.y()) > 2.0f || Math.abs(tr1.z()) > 2.0f) {
                    return false;
                }
                // Account for arbitrary left/right/billboard rotation around the anchor without shrinking.
                double reach = TEXT_BOUNDS.reach(trs.text(), trs.lineWidth(), maxScale);
                double minTx = Math.min(tr0.x(), tr1.x()), maxTx = Math.max(tr0.x(), tr1.x());
                double minTy = Math.min(tr0.y(), tr1.y()), maxTy = Math.max(tr0.y(), tr1.y());
                double minTz = Math.min(tr0.z(), tr1.z()), maxTz = Math.max(tr0.z(), tr1.z());
                minX = entity.getX() + minTx - reach; maxX = entity.getX() + maxTx + reach;
                minY = entity.getY() + minTy - reach; maxY = entity.getY() + maxTy + reach;
                minZ = entity.getZ() + minTz - reach; maxZ = entity.getZ() + maxTz + reach;
            } else {
                return false;
            }
        } else {
            AABB box = currentBounds != null ? currentBounds : RenderPlatform.cullingBox(renderer, entity);
            minX = box.minX; minY = box.minY; minZ = box.minZ;
            maxX = box.maxX; maxY = box.maxY; maxZ = box.maxZ;
        }
        if (maxX - minX > 8 || maxY - minY > 8 || maxZ - minZ > 8) return false;
        double dx = entity.xOld - entity.getX(), dy = entity.yOld - entity.getY(), dz = entity.zOld - entity.getZ();
        Mob mob = entity instanceof Mob m ? m : null;
        float mobScale = mob != null ? mob.getScale() : 1.0f;
        BOUNDS.entity(minX, minY, minZ, maxX, maxY, maxZ, dx, dy, dz, mobScale);
        if (shadowsOn) {
            // Vanilla EntityRenderer/MobRenderer contracts, inspected from 26.2 bytecode. Unknown
            // radius overrides use the engine's absolute 32-block cap instead of an estimate.
            float radius;
            if (isDisplay) {
                Display.RenderState rs = ((Display) entity).renderState();
                radius = rs != null ? Math.min(32, Math.max(0, rs.shadowRadius().get(1.0f))) : 0f;
            } else if (hasStandardShadow(renderer)) {
                radius = ((EntityRendererAccessor) renderer).ephemera$shadowRadius();
                if (mob != null) radius = radius * mobScale * mob.getAgeScale();
                radius = Math.min(32, radius);
            } else {
                radius = 32;
            }
            if (!Float.isFinite(radius)) return false;
            if (radius > 0f) {
                BOUNDS.shadow(entity.xOld, entity.yOld, entity.zOld,
                        entity.getX(), entity.getY(), entity.getZ(), radius);
            }
        }
        boolean hidden = cached(ENTITIES, entity.getId(), BOUNDS.x0, BOUNDS.y0, BOUNDS.z0,
                BOUNDS.x1, BOUNDS.y1, BOUNDS.z1, memo, block, hit);
        if (hidden) {
            if (memo != null && !isDisplay) {
                memo.stampExact(entity.getX(), entity.getY(), entity.getZ(),
                        entity.xOld, entity.yOld, entity.zOld,
                        entity.getBbWidth(), entity.getBbHeight(), shadowsOn);
            }
            occludedEntities++;
        }
        return hidden;
    }
    public static boolean cullBlockEntity(BlockEntity entity, boolean global, BlockEntityRenderer<?, ?> renderer) {
        if (!EphemeraCommon.config().blockEntityOcclusionCulling || global || !ready()
                || entity.getLevel() != level || entity instanceof BeaconBlockEntity
                || (hasGlobalBlockEntities && level.getGloballyRenderedBlockEntities().contains(entity))
                || renderer == null || renderer.shouldRenderOffScreen()
                || !isVanillaBeRenderer(renderer)) return false;
        // Type-specific envelopes cover moving lids, attached chest halves, hanging geometry, and hub props.
        if (!(entity instanceof ChestBlockEntity || entity instanceof EnderChestBlockEntity
                || entity instanceof SignBlockEntity || entity instanceof ShulkerBoxBlockEntity
                || entity instanceof BannerBlockEntity || entity instanceof SkullBlockEntity
                || entity instanceof DecoratedPotBlockEntity || entity instanceof EnchantingTableBlockEntity
                || entity instanceof LecternBlockEntity || entity instanceof CampfireBlockEntity
                || entity instanceof BrushableBlockEntity || entity instanceof SpawnerBlockEntity
                || entity instanceof ShelfBlockEntity)
                || !isVanillaBe(entity)) return false;
        BlockPos p = entity.getBlockPos();
        BOUNDS.block(p.getX(), p.getY(), p.getZ());
        BlockState state = entity.getBlockState();
        if (entity instanceof ChestBlockEntity && state.hasProperty(ChestBlock.TYPE)
                && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
            Direction neighbor = ChestBlock.getConnectedDirection(state);
            BOUNDS.x0 += Math.min(0, neighbor.getStepX()); BOUNDS.x1 += Math.max(0, neighbor.getStepX());
            BOUNDS.z0 += Math.min(0, neighbor.getStepZ()); BOUNDS.z1 += Math.max(0, neighbor.getStepZ());
        } else if (entity instanceof ShulkerBoxBlockEntity && state.hasProperty(ShulkerBoxBlock.FACING)) {
            // A shulker can open sideways or downward; include the complete swept lid.
            Direction facing = state.getValue(ShulkerBoxBlock.FACING);
            BOUNDS.x0 += Math.min(0, facing.getStepX()) * .5; BOUNDS.x1 += Math.max(0, facing.getStepX()) * .5;
            BOUNDS.y0 += Math.min(0, facing.getStepY()) * .5; BOUNDS.y1 += Math.max(0, facing.getStepY()) * .5;
            BOUNDS.z0 += Math.min(0, facing.getStepZ()) * .5; BOUNDS.z1 += Math.max(0, facing.getStepZ()) * .5;
            // The square lid also rotates about its facing axis while opening.
            BOUNDS.x0 -= .15; BOUNDS.z0 -= .15; BOUNDS.x1 += .15; BOUNDS.z1 += .15;
            if (facing.getStepY() == 0) { BOUNDS.y0 -= .25; BOUNDS.y1 += .25; }
        } else if (entity instanceof BannerBlockEntity) {
            BOUNDS.y1 = p.getY() + 2;
            if (state.getBlock() instanceof WallBannerBlock) BOUNDS.y0 = p.getY() - 1;
            BOUNDS.x0 -= .25; BOUNDS.z0 -= .25; BOUNDS.x1 += .25; BOUNDS.z1 += .25;
        } else if (entity instanceof HangingSignBlockEntity) {
            BOUNDS.y0 = p.getY() - 1;
            BOUNDS.x0 -= .5; BOUNDS.z0 -= .5; BOUNDS.x1 += .5; BOUNDS.z1 += .5;
        } else if (entity instanceof SignBlockEntity) {
            // Diagonal standing signs and their text can cross a block-cell corner.
            BOUNDS.x0 -= .25; BOUNDS.z0 -= .25; BOUNDS.x1 += .25; BOUNDS.z1 += .25;
        } else if (entity instanceof EnchantingTableBlockEntity || entity instanceof LecternBlockEntity) {
            // Include the floating / angled book above the block top.
            BOUNDS.y1 = p.getY() + 1.5;
        }
        boolean hidden = cached(BLOCK_ENTITIES, p.asLong(), BOUNDS.x0, BOUNDS.y0, BOUNDS.z0,
                BOUNDS.x1, BOUNDS.y1, BOUNDS.z1);
        if (hidden) occludedBlockEntities++;
        return hidden;
    }
    private static boolean ready() {
        if (!cameraValid || level == null) return false;
        Minecraft minecraft = Minecraft.getInstance();
        if (level != minecraft.level) return false;
        if (frameActive && Thread.currentThread() == renderThread) {
            Vec3 current = minecraft.gameRenderer.mainCamera().position();
            return current == lastCamPos || (cameraX == current.x && cameraY == current.y && cameraZ == current.z);
        }
        if (!minecraft.isSameThread()) return false;
        Vec3 current = minecraft.gameRenderer.mainCamera().position();
        return current == lastCamPos || (cameraX == current.x && cameraY == current.y && cameraZ == current.z);
    }
    private static int lower(double v) { return (int) Math.floor(v * 4); }
    private static int upper(double v) { return (int) Math.ceil(v * 4); }
    private static boolean cached(DirectMappedSweepCache cache, long id,
                                  double x0, double y0, double z0, double x1, double y1, double z1) {
        return cached(cache, id, x0, y0, z0, x1, y1, z1, null, 0, false);
    }
    private static boolean cached(DirectMappedSweepCache cache, long id,
                                  double x0, double y0, double z0, double x1, double y1, double z1,
                                  EntitySweepMemo memo, long block, boolean hit) {
        if (!finite(x0, y0, z0, x1, y1, z1)) return false;
        // Same bound as particles: every blocker the sweep can read stays strictly inside the 320-block
        // chunk invalidation radius, so an edit to any of them always bumps terrainStamp. Fail open beyond.
        double fx = Math.max(Math.abs(x0 - cameraX), Math.abs(x1 - cameraX));
        double fz = Math.max(Math.abs(z0 - cameraZ), Math.abs(z1 - cameraZ));
        if (fx * fx + fz * fz > ENTITY_OCCLUSION_MAX_HORIZ_SQ) return false;
        int cx = camCellX, cy = camCellY, cz = camCellZ;
        int ax = lower(x0), ay = lower(y0), az = lower(z0), bx = upper(x1), by = upper(y1), bz = upper(z1);
        if (hit && memo.covers(ax, ay, az, bx, by, bz)) return true;
        long time = frameActive ? now : System.nanoTime();
        long stamp = terrainStamp;
        int result = cache.lookup(id, stamp, time, cx, cy, cz, ax, ay, az, bx, by, bz);
        if (result != DirectMappedSweepCache.MISS) {
            boolean hidden = result == DirectMappedSweepCache.OCCLUDED;
            if (memo != null) memo.put(exclusionEpoch, stamp, block, cx, cy, cz, ax, ay, az, bx, by, bz, hidden);
            return hidden;
        }
        if (frameActive) {
            int lastRes = cache.lastResultForId(id);
            if (lastRes == DirectMappedSweepCache.VISIBLE) {
                double distSq = fx * fx + fz * fz;
                if (distSq > 96.0 * 96.0) {
                    if (((frame + id) & 3L) != 0L) {
                        return false;
                    }
                } else if (distSq > 48.0 * 48.0 && ((frame + id) & 1L) != 0L) {
                    return false;
                }
            }
            int limit = lastRes == DirectMappedSweepCache.OCCLUDED
                    ? MAX_OCCLUDED_RECHECK_TESTS
                    : MAX_SWEEP_TESTS_PER_FRAME;
            if (frameSweepTests >= limit) {
                // Fail open without polluting the cache so remaining entities refresh cleanly on the next frame.
                return false;
            }
        }
        boolean hidden = sweep(cx, cy, cz, ax * .25, ay * .25, az * .25, bx * .25, by * .25, bz * .25);
        if (frameActive) {
            frameSweepTests += SWEEP.lastTestsUsed();
        }
        cache.put(id, stamp, time, cx, cy, cz, ax, ay, az, bx, by, bz, hidden);
        if (memo != null) memo.put(exclusionEpoch, stamp, block, cx, cy, cz, ax, ay, az, bx, by, bz, hidden);
        return hidden;
    }
    private static boolean finite(double a, double b, double c, double d, double e, double f) {
        return Double.isFinite(a) && Double.isFinite(b) && Double.isFinite(c) && Double.isFinite(d)
                && Double.isFinite(e) && Double.isFinite(f) && a <= d && b <= e && c <= f
                && Math.max(Math.max(Math.abs(a), Math.abs(d)), Math.max(Math.abs(c), Math.abs(f))) < 30_000_064;
    }
    public static boolean boxOccluded(double x0, double y0, double z0, double x1, double y1, double z1) {
        if (!ready() || !finite(x0, y0, z0, x1, y1, z1)) return false;
        // Equal quantized bounds share the proof across weather and API consumers.
        // Complete bounds remain in the key, so this hash can only cause eviction.
        long id = (long) lower(x0 - .125) * 73428767L ^ (long) lower(y0 - .125) * 912931L
                ^ (long) lower(z0 - .125) * 438289L;
        try { return cached(BOX_QUERIES, id, x0 - .125, y0 - .125, z0 - .125, x1 + .125, y1 + .125, z1 + .125); }
        finally { if (!frameActive) releaseSection(); }
    }
    private static boolean sweep(int cx, int cy, int cz, double x0, double y0, double z0, double x1, double y1, double z1) {
        try {
            return SWEEP.isOccluded(cx * .25 - .125, cy * .25 - .125, cz * .25 - .125,
                    cx * .25 + .375, cy * .25 + .375, cz * .25 + .375, x0, y0, z0, x1, y1, z1);
        } finally { if (!frameActive) releaseSection(); }
    }
    public static boolean isOpaque(int x, int y, int z) {
        if (!ready()) return false;
        try { return isOpaqueUnchecked(x, y, z); }
        finally { if (!frameActive) releaseSection(); }
    }
    private static boolean isOpaqueUnchecked(int x, int y, int z) {
        return SECTIONS.isOpaque(level, x, y, z, sectionResetStamp, frame);
    }
    static final double PARTICLE_OCCLUSION_MAX_HORIZ_SQ = 288.0 * 288.0;
    static final double ENTITY_OCCLUSION_MAX_HORIZ_SQ = PARTICLE_OCCLUSION_MAX_HORIZ_SQ;
    public static boolean particleOccluded(double x, double y, double z, double radius) {
        if (!ready()) return false;
        double dx = x - cameraX, dz = z - cameraZ;
        if (dx * dx + dz * dz > PARTICLE_OCCLUSION_MAX_HORIZ_SQ) return false;
        try { return PARTICLES.isOccluded(cameraX, cameraY, cameraZ, x, y, z, radius, frame, terrainStamp); }
        finally { if (!frameActive) releaseSection(); }
    }
    /** Checked once at particle-extraction start so per-particle tests skip Minecraft/camera/thread checks. */
    public static boolean isReadyForParticles(Camera camera) {
        if (!frameActive || !ready() || camera == null) return false;
        var pos = camera.position();
        if (cameraX != pos.x || cameraY != pos.y || cameraZ != pos.z) return false;
        return PARTICLES.prepareFrame(cameraX, cameraY, cameraZ, frame, terrainStamp);
    }
    public static long particleOccEpoch() { return PARTICLES.currentEpoch(); }
    public static double particleOccCamX() { return cameraX; }
    public static double particleOccCamY() { return cameraY; }
    public static double particleOccCamZ() { return cameraZ; }
    public static double particleOccAnchorX() { return PARTICLES.anchorX(); }
    public static double particleOccAnchorY() { return PARTICLES.anchorY(); }
    public static double particleOccAnchorZ() { return PARTICLES.anchorZ(); }
    public static boolean isParticleOccSnapshotValid(long expectedEpoch, double expectedCamX, double expectedCamZ) {
        return frameActive && cameraValid && PARTICLES.isCameraValid()
                && PARTICLES.currentEpoch() == expectedEpoch
                && PARTICLES.currentTerrainStamp() == terrainStamp
                && cameraX == expectedCamX && cameraZ == expectedCamZ;
    }
    /** Fast unchecked particle occlusion probe; caller must have verified {@link #isReadyForParticles} this frame. */
    public static boolean particleOccludedFast(double x, double y, double z, double radius) {
        return particleOccludedFast(x, y, z, radius, Double.NaN);
    }

    /** Fast unchecked particle occlusion probe with optional camera forward depth for distance-check elision. */
    public static boolean particleOccludedFast(double x, double y, double z, double radius, double forwardDepth) {
        if (!frameActive || !cameraValid || PARTICLES.currentTerrainStamp() != terrainStamp) return false;
        // Bound occlusion proofs strictly within the 320-block chunk invalidation radius (with 32-block slack)
        // so chunk edits affecting any intervening blocker always bump terrainStamp.
        double dx = x - cameraX, dz = z - cameraZ;
        if (dx * dx + dz * dz > PARTICLE_OCCLUSION_MAX_HORIZ_SQ) return false;
        return PARTICLES.isOccludedFast(x, y, z, radius, forwardDepth);
    }

    /** Per-particle-cached unchecked occlusion probe avoiding cell-table hashing while a particle stays in one cell. */
    public static boolean particleOccludedFast(
            net.minecraft.client.particle.Particle particle,
            double x, double y, double z, double radius, double forwardDepth) {
        if (!frameActive || !cameraValid || PARTICLES.currentTerrainStamp() != terrainStamp) return false;
        double dx = x - cameraX, dz = z - cameraZ;
        if (dx * dx + dz * dz > PARTICLE_OCCLUSION_MAX_HORIZ_SQ) return false;
        if (particle instanceof ParticleOcclusionCacheAccess cache) {
            int res = PARTICLES.queryFastWithCache(x, y, z, radius, forwardDepth,
                    cache.ephemera$occKey(), cache.ephemera$occState());
            if ((res & 2) != 0) {
                cache.ephemera$setOccCache(PARTICLES.lastResolvedKey(), PARTICLES.lastResolvedState());
            }
            return (res & 1) != 0;
        }
        return PARTICLES.isOccludedFast(x, y, z, radius, forwardDepth);
    }

    /**
     * Direct pre-checked cell probe for {@code ParticleCullingManager}: caller already verified
     * snapshot validity, coordinate/radius/distance bounds, and missed the per-particle cache.
     * Returns bit 0 = occluded, bit 1 = resolved (safe to memoize in group MRU).
     */
    public static int particleOccludedCellPrechecked(
            ParticleOcclusionCacheAccess cache, int bx, int by, int bz, long cellKey) {
        if (!frameActive || !cameraValid || PARTICLES.currentTerrainStamp() != terrainStamp) return 0;
        int res = PARTICLES.queryPrecheckedCell(bx, by, bz, cellKey);
        if ((res & 2) != 0 && cache != null) {
            cache.ephemera$setOccCache(PARTICLES.lastResolvedKey(), PARTICLES.lastResolvedState());
        }
        return res;
    }
    public static long terrainStamp() { return terrainStamp; }
    public static boolean sectionVisible(int x, int y, int z) {
        if (!ready() || frustum == null) return true;
        double x0 = x * 16.0, y0 = y * 16.0, z0 = z * 16.0;
        if (!finite(x0, y0, z0, x0 + 16, y0 + 16, z0 + 16)) return true;
        int result = ((FrustumAccessor) frustum).ephemera$cube(x0, y0, z0, x0 + 16, y0 + 16, z0 + 16);
        return (result == -1 || result == -2) && !boxOccluded(x0, y0, z0, x0 + 16, y0 + 16, z0 + 16);
    }
    /** Frustum- and occlusion-culls a 1x1x1 transient block; fails open when occlusion state is not ready. */
    public static boolean shouldSubmitTransientBlock(BlockPos pos) {
        if (pos == null || !EphemeraCommon.config().entityOcclusionCulling || !ready()) return true;
        double x = pos.getX(), y = pos.getY(), z = pos.getZ();
        if (frustum != null) {
            int vis = ((FrustumAccessor) frustum).ephemera$cube(x, y, z, x + 1.0, y + 1.0, z + 1.0);
            if (vis != -1 && vis != -2) return false;
        }
        try { return !cached(BOX_QUERIES, pos.asLong(), x, y, z, x + 1.0, y + 1.0, z + 1.0); }
        finally { if (!frameActive) releaseSection(); }
    }
    public static int visibleSections() { return visibleSections; }
    public static int occludedEntities() { return occludedEntities; }
    public static int occludedBlockEntities() { return occludedBlockEntities; }
    public static Frustum frustum() { return frustum; }
    public static boolean frameActive() { return frameActive; }
}
