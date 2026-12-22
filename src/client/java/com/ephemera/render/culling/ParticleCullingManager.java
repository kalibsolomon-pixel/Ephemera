package com.ephemera.render.culling;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.culling.ParticleCellOcclusion;
import com.ephemera.core.render.ParticleSnapshotLayout;
import com.ephemera.core.render.ParticleSnapshotState;
import com.ephemera.engine.client.TickSpreader;
import com.ephemera.core.render.SheetCaps;
import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.mixin.client.fastwrite.QuadParticleStorageAccess;
import com.ephemera.mixin.client.particle.CameraDepthAccessor;
import com.ephemera.mixin.client.particle.FrustumAccessor;
import com.ephemera.mixin.client.particle.ParticleAccessor;
import com.ephemera.mixin.client.particle.SingleQuadParticleAccessor;
import com.ephemera.render.instancing.InstancedGpu;
import com.ephemera.render.instancing.InstancingPolicy;
import com.ephemera.render.instancing.ParticleGpuFrame;
import com.ephemera.render.instancing.ParticleGpuRunHolder;
import com.ephemera.render.instancing.ParticleGpuSnapshot;
import com.ephemera.render.terrain.FrustumFastCube;
import com.ephemera.visuals.DynamicLightTracker;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.Arrays;
import java.util.Queue;
import java.util.Set;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.CrashReport;
import net.minecraft.CrashReportCategory;
import net.minecraft.ReportedException;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleRenderType;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.util.ARGB;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.Mth;
import net.minecraft.world.level.BlockAndLightGetter;
import org.joml.Quaternionf;
import org.joml.Quaternionfc;
import org.jspecify.annotations.Nullable;

/** Primitive coordinates throughout the hot path: no streams, boxed doubles, or temporary boxes. */
public final class ParticleCullingManager {
    private static final long[] LIGHT_KEYS = new long[4096], LIGHT_EPOCHS = new long[4096];
    private static final int[] LIGHT_VALUES = new int[4096];
    private static final int[] LIGHT_XS = new int[4096], LIGHT_YS = new int[4096], LIGHT_ZS = new int[4096];
    private static final SingleQuadParticle.Layer[] SHEETS = new SingleQuadParticle.Layer[64];
    private static final int[] SHEET_COUNTS = new int[64];
    private static final BlockPos.MutableBlockPos LIGHT_POS = new BlockPos.MutableBlockPos();
    private static final BlockPos.MutableBlockPos DIRECT_LIGHT_POS = new BlockPos.MutableBlockPos();
    private static final Quaternionf RENDER_ROTATION = new Quaternionf();
    private static final ThreadLocal<Quaternionf> ROTATION = ThreadLocal.withInitial(Quaternionf::new);
    private static volatile Thread renderThread;
    private static final long LIGHT_CACHE_TTL_NS = 50_000_000L; // 1 game tick (20 Hz); terrain/light edits invalidate immediately
    private static long lightEpoch = 1;
    private static long lastLightEpochNs;
    private static ClientLevel lastLightLevel;
    // Render-thread 1-entry MRU for clustered particles sharing a block cell (e.g. flames/smoke/splashes).
    private static long lastLightMruEpoch;
    private static boolean lastLightMruLoaded;
    private static int lastLightMruBx, lastLightMruBy, lastLightMruBz, lastLightMruValue;
    // Render-thread scratch arrays for per-group frustum plane hoisting (non-reentrant: guarded by groupDepth != 0 early exit).
    private static final double[] GROUP_FRUSTUM_CAM = new double[3];
    private static final float[] GROUP_FRUSTUM_PLANES = new float[30];
    private static boolean extracting;
    private static boolean frameCulling;
    private static boolean frameOcclusion;
    private static boolean frameOcclusionReady;
    private static boolean frameLightmapCache;
    private static int frameMaxPerSheet;
    /** Squared draw distance around the camera, infinite without a limit. */
    private static double frameMaxDistanceSq = Double.POSITIVE_INFINITY;
    private static int frameQuadCount;
    private static ClientLevel frameLevel;
    private static Camera frameCamera;
    private static Frustum frameFrustum;
    private static FrustumFastCube frameFastFrustum;
    private static double frameCamX, frameCamY, frameCamZ;
    private static float frameFwdX, frameFwdY, frameFwdZ;
    private static boolean frameDepthCheck;
    private static float frameDepthFar;
    // Re-entrancy guard for extractQuadGroupFast (render-thread only; nested groups fall back to vanilla).
    private static int groupDepth;
    // Per-particle handoff from extractQuadGroupFast -> SingleQuadParticle.extract/extractRotatedQuad (render-thread only).
    private static SingleQuadParticle lastExtractedParticle;
    private static float lastExtractedTick;
    private static float lastExtractedQuadSize;
    // 2-entry MRU so alternating particle classes (e.g. Flame + Smoke) avoid ClassValue lookups.
    private static Class<?> lastQuadClass0, lastQuadClass1;
    private static short lastQuadFlags0, lastQuadFlags1;
    /** Single-reference positive-only rotation reuse cache (atomic reference read, zero off-thread tearing). */
    private static Class<?> lastSafeRotClass;
    private static SingleQuadParticle.Layer lastSheetLayer;
    private static int lastSheetIdx;
    // Per-group hoisted context (render-thread only, non-reentrant via groupDepth guard).
    private static double grpCamX, grpCamY, grpCamZ;
    private static float grpCamQx, grpCamQy, grpCamQz, grpCamQw;
    private static float grpFwdX, grpFwdY, grpFwdZ;
    private static boolean grpDepthCheck;
    private static float grpDepthFar;
    private static boolean grpPlanesLoaded;
    private static double grpFCamX, grpFCamY, grpFCamZ;
    private static FrustumFastCube grpFastCube;
    private static boolean grpOccReady;
    private static boolean grpOccSnapshotValid;
    private static long grpOccEpoch;
    private static long grpOccTerrainStamp;
    private static double grpOccCamX, grpOccCamY, grpOccCamZ;
    private static double grpOccAnchorX, grpOccAnchorY, grpOccAnchorZ;
    private static long grpOccLastKey;
    private static int grpOccLastResult = -1;
    private static boolean grpInlineExtract;
    private static boolean grpDirectLight;
    private static boolean grpDynamicLights;
    private static long grpDynamicLightEpoch;
    private static ClientLevel grpCachedLevel;
    // Sign bit marks per-particle cached quad flags as resolved (0 = uninitialized).
    private static final short FLAG_RESOLVED = (short) 0x8000;
    private static final short FLAG_STANDARD = 1;
    private static final short FLAG_VANILLA_LIGHT = 2;
    private static final short FLAG_VANILLA_FACING = 4;
    private static final short FLAG_INLINE_CLASS_CLEAN = 8;
    private static final short FLAG_VANILLA_UV = 16;
    private static final short FLAG_VANILLA_QUAD_SIZE = 32;
    private static final short FLAG_CONST_LAYER = 64;
    private static final short FLAG_INLINE_LIGHT = 128;
    // Inline light transform codes stored in the QUAD_FLAGS high byte (below). Each code replicates
    // the named vanilla subclass's getLightCoords override bit-exactly on top of a single
    // lightDirectRenderThread base lookup, verified against MC 26.2 and MC 26.3 bytecode (the bodies
    // are identical in both jars). Classes reading a per-subclass {@code isGlowing} field
    // (DripParticle, FlyTowardsPositionParticle, EmissiveRisingParticle/SoulParticle) and
    // FireflyParticle stay on the virtual path: no shared accessor exists for their state.
    private static final byte XFORM_NONE = 0;
    private static final byte XFORM_FULLBRIGHT = 2;
    private static final byte XFORM_WITH_BLOCK_15 = 3;
    private static final byte XFORM_FLAME = 4;
    private static final byte XFORM_PORTAL = 5;
    static final int FULLBRIGHT_LIGHT = 15728880;
    private static final int UNLOADED_LIGHT = 15728640;
    private static final Set<String> XFORM_FULLBRIGHT_CLASSES = Set.of(
        "AttackSweepParticle", "GustParticle", "HugeExplosionParticle",
        "SimpleAnimatedParticle", "TrailParticle"
    );
    private static final Set<String> XFORM_WITH_BLOCK_15_CLASSES = Set.of(
        "LavaParticle", "SculkChargeParticle", "SculkChargePopParticle", "ShriekParticle",
        "TrialSpawnerDetectionParticle", "VibrationSignalParticle", "FlyStraightTowardsParticle"
    );
    private static final Set<String> XFORM_FLAME_CLASSES = Set.of("FlameParticle", "GlowParticle");
    private static final Set<String> XFORM_PORTAL_CLASSES = Set.of("PortalParticle");
    // Bytecode-verified vanilla SingleQuadParticle subclasses whose getLayer() returns a constant
    // SingleQuadParticle.Layer static field or immutable per-instance final field (union of MC 26.2
    // and MC 26.3; cached per particle instance on ParticleOcclusionCacheAccess). Excludes dynamic
    // layers (BlockMarker, BreakingItemParticle, FlyTowardsPositionParticle).
    private static final Set<String> CONSTANT_LAYER_CLASSES = Set.of(
        "net.minecraft.client.particle.AttackSweepParticle",
        "net.minecraft.client.particle.BaseAshSmokeParticle",
        "net.minecraft.client.particle.BubbleColumnUpParticle",
        "net.minecraft.client.particle.BubbleParticle",
        "net.minecraft.client.particle.BubblePopParticle",
        "net.minecraft.client.particle.CampfireSmokeParticle",
        "net.minecraft.client.particle.CritParticle",
        "net.minecraft.client.particle.DragonBreathParticle",
        "net.minecraft.client.particle.DripParticle",
        "net.minecraft.client.particle.DustParticleBase",
        "net.minecraft.client.particle.EmissiveRisingParticle",
        "net.minecraft.client.particle.ExplodeParticle",
        "net.minecraft.client.particle.FallingDustParticle",
        "net.minecraft.client.particle.FallingLeavesParticle",
        "net.minecraft.client.particle.FallingParticle",
        "net.minecraft.client.particle.FireflyParticle",
        "net.minecraft.client.particle.FireworkParticles$OverlayParticle",
        "net.minecraft.client.particle.FlameParticle",
        "net.minecraft.client.particle.FlyStraightTowardsParticle",
        "net.minecraft.client.particle.GeyserPlumeParticle",
        "net.minecraft.client.particle.GlowParticle",
        "net.minecraft.client.particle.GustParticle",
        "net.minecraft.client.particle.HeartParticle",
        "net.minecraft.client.particle.HugeExplosionParticle",
        "net.minecraft.client.particle.LavaParticle",
        "net.minecraft.client.particle.NoteParticle",
        "net.minecraft.client.particle.NoxiousGasParticle",
        "net.minecraft.client.particle.PlayerCloudParticle",
        "net.minecraft.client.particle.PortalParticle",
        "net.minecraft.client.particle.SculkChargeParticle",
        "net.minecraft.client.particle.SculkChargePopParticle",
        "net.minecraft.client.particle.ShriekParticle",
        "net.minecraft.client.particle.SimpleAnimatedParticle",
        "net.minecraft.client.particle.SimpleVerticalParticle",
        "net.minecraft.client.particle.SnowflakeParticle",
        "net.minecraft.client.particle.SoulParticle",
        "net.minecraft.client.particle.SpellParticle",
        "net.minecraft.client.particle.SulfurBubbleParticle",
        "net.minecraft.client.particle.SuspendedParticle",
        "net.minecraft.client.particle.SuspendedTownParticle",
        "net.minecraft.client.particle.TerrainParticle",
        "net.minecraft.client.particle.TrailParticle",
        "net.minecraft.client.particle.TrialSpawnerDetectionParticle",
        "net.minecraft.client.particle.VibrationSignalParticle",
        "net.minecraft.client.particle.WakeParticle",
        "net.minecraft.client.particle.WaterCurrentDownParticle",
        "net.minecraft.client.particle.WaterDropParticle"
    );
    // Cached runtime compatibility gates: -1 = uninitialized, 0 = disabled, 1 = allowed.
    private static volatile int inlineExtractGate = -1;
    private static volatile int directLightGate = -1;
    private static volatile int particleClassCleanGate = -1;
    private static volatile int frustumSnapshotGate = -1;
    // Only inherited vanilla quad extraction has the size contract used for the envelope.
    // Low byte: FLAG_* bits; high byte: inline light transform code (XFORM_*).
    private static final ClassValue<Short> QUAD_FLAGS = new ClassValue<>() {
        @Override protected Short computeValue(Class<?> type) {
            if (!type.getName().startsWith("net.minecraft.client.particle.")) return FLAG_RESOLVED;
            try {
                boolean std = true;
                boolean vanillaLight = true;
                boolean vanillaUv = true;
                boolean cleanHierarchy = true;
                Class<?> layerDeclarer = null;
                Class<?> lightDeclarer = null;
                for (Class<?> c = type; c != null && c != SingleQuadParticle.class; c = c.getSuperclass()) {
                    if (cleanHierarchy && ClientMixinIntrospection.hasForeignMethodHooks(c)) {
                        cleanHierarchy = false;
                    }
                    for (var method : c.getDeclaredMethods()) {
                        String name = method.getName();
                        int params = method.getParameterCount();
                        if (name.equals("extractRotatedQuad")) {
                            std = false;
                        } else if (name.equals("getLightCoords")
                                && params == 1
                                && method.getParameterTypes()[0] == float.class) {
                            vanillaLight = false;
                            if (lightDeclarer == null) lightDeclarer = c;
                        } else if (params == 0 && (name.equals("getU0") || name.equals("getU1")
                                || name.equals("getV0") || name.equals("getV1"))) {
                            vanillaUv = false;
                        } else if (layerDeclarer == null && params == 0 && name.equals("getLayer")
                                && !method.isBridge()
                                && method.getReturnType() == SingleQuadParticle.Layer.class) {
                            layerDeclarer = c;
                        }
                    }
                }
                if (std && type.getMethod("extract", QuadParticleRenderState.class,
                        Camera.class, float.class).getDeclaringClass() != SingleQuadParticle.class) {
                    std = false;
                }
                if (!std) return FLAG_RESOLVED;
                // Also inspect SingleQuadParticle -> Particle superclass chain for protected getLightCoords overrides.
                if (vanillaLight) {
                    for (Class<?> c = SingleQuadParticle.class; c != null && c != Particle.class; c = c.getSuperclass()) {
                        for (var method : c.getDeclaredMethods()) {
                            if (method.getName().equals("getLightCoords")
                                    && method.getParameterCount() == 1
                                    && method.getParameterTypes()[0] == float.class) {
                                vanillaLight = false;
                                break;
                            }
                        }
                    }
                }
                boolean vanillaFacing = type.getMethod("getFacingCameraMode").getDeclaringClass() == SingleQuadParticle.class;
                boolean vanillaQuadSize = type.getMethod("getQuadSize", float.class).getDeclaringClass() == SingleQuadParticle.class;
                int flags = FLAG_STANDARD;
                if (vanillaLight) flags |= FLAG_VANILLA_LIGHT;
                if (vanillaFacing) flags |= FLAG_VANILLA_FACING;
                if (cleanHierarchy) flags |= FLAG_INLINE_CLASS_CLEAN;
                if (vanillaUv) flags |= FLAG_VANILLA_UV;
                if (cleanHierarchy && vanillaQuadSize) flags |= FLAG_VANILLA_QUAD_SIZE;
                if (cleanHierarchy && layerDeclarer != null && CONSTANT_LAYER_CLASSES.contains(layerDeclarer.getName())) {
                    flags |= FLAG_CONST_LAYER;
                }
                // Inline light: the most-derived getLightCoords(float) declarer above Particle is the
                // one virtual dispatch resolves to; only a bytecode-verified pure transform over the
                // standard chain may be inlined, and only with a mixin-clean hierarchy.
                byte xform = XFORM_NONE;
                if (cleanHierarchy && !vanillaLight && lightDeclarer != null) {
                    xform = lightXformFor(lightDeclarer.getSimpleName());
                }
                if (xform != XFORM_NONE) flags |= FLAG_INLINE_LIGHT;
                return (short) (flags | ((xform & 0x7F) << 8) | FLAG_RESOLVED);
            } catch (ReflectiveOperationException e) { return FLAG_RESOLVED; }
        }
    };

    private static byte lightXformFor(String declarerSimpleName) {
        if (XFORM_FULLBRIGHT_CLASSES.contains(declarerSimpleName)) return XFORM_FULLBRIGHT;
        if (XFORM_WITH_BLOCK_15_CLASSES.contains(declarerSimpleName)) return XFORM_WITH_BLOCK_15;
        if (XFORM_FLAME_CLASSES.contains(declarerSimpleName)) return XFORM_FLAME;
        if (XFORM_PORTAL_CLASSES.contains(declarerSimpleName)) return XFORM_PORTAL;
        return XFORM_NONE;
    }

    /**
     * {@code FlameParticle}/{@code GlowParticle} emission progress, replicating vanilla's
     * {@code ((float) age + partialTick) / (float) lifetime} operation order bit-exactly.
     */
    static float flameEmissionProgress(int age, float partialTick, int lifetime) {
        return (age + partialTick) / lifetime;
    }

    /**
     * {@code PortalParticle} quartic fade, replicating vanilla's
     * {@code f = age / (float) lifetime; f *= f; f *= f;} operation order bit-exactly.
     */
    static float portalEmissionFade(int age, int lifetime) {
        float f = age / (float) lifetime;
        f *= f;
        f *= f;
        return f;
    }

    /**
     * Applies the bytecode-verified inline light transform over the {@code lightDirectRenderThread}
     * base lookup, matching the effective vanilla override bit-exactly. Falls back to the virtual
     * call only for codes outside the verified table (cannot happen for flag-derived inputs).
     */
    private static int inlineLight(ParticleAccessor p, byte xform, float tick, int base) {
        switch (xform) {
            case XFORM_WITH_BLOCK_15: return LightCoordsUtil.withBlock(base, 15);
            case XFORM_FLAME:
                return LightCoordsUtil.addSmoothBlockEmission(
                    base, flameEmissionProgress(p.ephemera$age(), tick, p.ephemera$lifetime()));
            case XFORM_PORTAL:
                return LightCoordsUtil.addSmoothBlockEmission(
                    base, portalEmissionFade(p.ephemera$age(), p.ephemera$lifetime()));
            default: return p.ephemera$lightCoords(tick);
        }
    }

    // A full int triplet distinguishes positions that alias in BlockPos.asLong.
    static long cachedLightState(ParticleOcclusionCacheAccess cache, long epoch, int bx, int by, int bz) {
        if (cache != null) {
            long state = cache.ephemera$lightState();
            if ((state >>> 1) == epoch && cache.ephemera$lightX() == bx
                    && cache.ephemera$lightY() == by && cache.ephemera$lightZ() == bz) {
                return state;
            }
        }
        return 0L;
    }

    private static boolean anyModLoaded(String... modIds) {
        FabricLoader loader = FabricLoader.getInstance();
        for (String id : modIds) {
            if (loader.isModLoaded(id)) return true;
        }
        return false;
    }
    private static boolean isInlineExtractAllowed() {
        int g = inlineExtractGate;
        if (g >= 0) return g == 1;
        boolean ok = !anyModLoaded(
                "sodium", "iris", "oculus", "vulkanmod", "particle_core", "badoptimizations",
                "optifabric", "immediatelyfast", "physicsmod", "particular", "subtle_effects", "visuality")
            && !ClientMixinIntrospection.hasForeignMethodHooks(SingleQuadParticle.class)
            && !ClientMixinIntrospection.hasForeignMethodHooks(Particle.class)
            && !ClientMixinIntrospection.hasForeignMethodHooks(QuadParticleRenderState.class);
        inlineExtractGate = ok ? 1 : 0;
        return ok;
    }
    private static boolean isDirectLightAllowed() {
        int g = directLightGate;
        if (g >= 0) return g == 1;
        boolean ok = isInlineExtractAllowed() && !anyModLoaded(
                "lambdynlights", "lambdynlights_api", "dynamiclights", "ryoamiclights",
                "sodiumdynamiclights", "lucent", "shimmer", "tschipcraft_dynamiclights");
        directLightGate = ok ? 1 : 0;
        return ok;
    }
    private static boolean isParticleClassClean() {
        int g = particleClassCleanGate;
        if (g >= 0) return g == 1;
        boolean ok = !ClientMixinIntrospection.hasForeignMethodHooks(Particle.class);
        particleClassCleanGate = ok ? 1 : 0;
        return ok;
    }
    private static boolean isFrustumSnapshotAllowed() {
        int g = frustumSnapshotGate;
        if (g >= 0) return g == 1;
        boolean ok = !ClientMixinIntrospection.hasForeignMethodHooks(Frustum.class);
        frustumSnapshotGate = ok ? 1 : 0;
        return ok;
    }
    private ParticleCullingManager() { }
    public static void beginFrame() { beginFrame(null); }
    public static void beginFrame(Camera camera) { beginFrame(camera, Integer.MAX_VALUE); }
    public static void beginFrame(Camera camera, int quadCount) {
        frameQuadCount = quadCount;
        extracting = true;
        renderThread = Thread.currentThread();
        ParticleGpuFrame.beginFrame();
        groupDepth = 0;
        lastExtractedParticle = null;
        Arrays.fill(SHEET_COUNTS, 0);
        lastSheetLayer = null;
        lastSheetIdx = -1;
        var cfg = EphemeraCommon.config();
        frameCulling = cfg.particleCulling;
        frameOcclusion = cfg.particleOcclusionCulling;
        frameLightmapCache = cfg.particleLightmapCache;
        frameMaxPerSheet = cfg.maxParticlesPerSheet;
        ClientLevel lvl = Minecraft.getInstance().level;
        frameMaxDistanceSq = DrawDistanceLimits.particleDistanceSq();
        if (frameMaxDistanceSq != Double.POSITIVE_INFINITY && lvl != null) DrawDistanceLimits.holdParticleCamera(lvl.getGameTime());
        frameLevel = lvl;
        long nowNs = EntityOcclusionManager.frameTimeNs();
        if (lvl != lastLightLevel || nowNs - lastLightEpochNs >= LIGHT_CACHE_TTL_NS) {
            lightEpoch++;
            lastLightMruEpoch = 0L;
            lastLightLevel = lvl;
            lastLightEpochNs = nowNs;
        }
        frameCamera = camera;
        frameFrustum = null;
        frameFastFrustum = null;
        if (camera != null) {
            var pos = camera.position();
            frameCamX = pos.x; frameCamY = pos.y; frameCamZ = pos.z;
            var fwd = camera.forwardVector();
            frameFwdX = fwd.x(); frameFwdY = fwd.y(); frameFwdZ = fwd.z();
            frameDepthCheck = camera.getCapturedFrustum() == null && !camera.isPanoramicMode();
            frameDepthFar = frameDepthCheck ? ((CameraDepthAccessor) camera).ephemera$depthFar() : 0f;
            frameOcclusionReady = frameOcclusion && EntityOcclusionManager.isReadyForParticles(camera);
            Frustum cull = camera.getCullFrustum();
            frameFrustum = cull;
            frameFastFrustum = cull instanceof FrustumFastCube fc ? fc : null;
        } else {
            frameDepthCheck = false;
            frameOcclusionReady = false;
        }
    }
    public static void endFrame() {
        extracting = false;
        groupDepth = 0;
        lastExtractedParticle = null;
        frameCamera = null;
        frameLevel = null;
        frameFrustum = null;
        frameFastFrustum = null;
        grpFastCube = null;
        grpCachedLevel = null;
        frameOcclusionReady = false;
        Arrays.fill(SHEETS, null);
    }
    public static void reset() {
        endFrame();
        ParticleGpuSnapshot.invalidateLight();
        lightEpoch++;
        lastLightMruEpoch = 0L;
        lastLightLevel = null;
        lastLightEpochNs = 0L;
        Arrays.fill(SHEET_COUNTS, 0);
        lastQuadClass0 = null;
        lastQuadClass1 = null;
        lastQuadFlags0 = 0;
        lastQuadFlags1 = 0;
        lastSafeRotClass = null;
        lastSheetLayer = null;
        lastSheetIdx = -1;
    }
    /** Drops the previous-level reference; the next level seen starts a new light epoch as before. */
    public static void releaseLevel() {
        lastLightLevel = null;
        ParticleGpuSnapshot.invalidateLight();
    }
    public static void invalidateLight() {
        lightEpoch++;
        lastLightMruEpoch = 0L;
        ParticleGpuSnapshot.invalidateLight();
    }
    /**
     * Rotation reuse is safe for particle classes that do not override {@code
     * extractRotatedQuad}: vanilla fills the quaternion (FacingCameraMode.setRotation) and
     * consumes it within extract, so nothing escapes. An overriding subclass could stash or
     * recursively extract the shared instance beyond that window, so it keeps a private one.
     */
    private static final ClassValue<Boolean> SAFE_ROTATION_REUSE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            for (Class<?> c = type; c != null && c != SingleQuadParticle.class; c = c.getSuperclass()) {
                for (var m : c.getDeclaredMethods()) {
                    if ("extractRotatedQuad".equals(m.getName())) {
                        return false;
                    }
                }
            }
            return true;
        }
    };
    public static Quaternionf tryReuseRotation(SingleQuadParticle particle) {
        Thread cur = Thread.currentThread();
        if (cur == renderThread && particle == lastExtractedParticle) {
            // Standard quad already validated on render thread in extractQuadGroupFast (no extractRotatedQuad override).
            return RENDER_ROTATION.identity();
        }
        Class<?> cls = particle.getClass();
        if (cls != lastSafeRotClass) {
            if (!SAFE_ROTATION_REUSE.get(cls)) {
                return null;
            }
            lastSafeRotClass = cls;
        }
        if (cur == renderThread) {
            return RENDER_ROTATION.identity();
        }
        if (renderThread == null && RenderSystem.isOnRenderThread()) {
            renderThread = cur;
            return RENDER_ROTATION.identity();
        }
        return ROTATION.get().identity();
    }
    /**
     * One-shot handoff returning the quad size already computed during {@link #extractQuadGroupFast}
     * for the active standard particle on the render thread, or {@link Float#NaN} to invoke
     * {@code getQuadSize}. Clears the active particle slot on consumption.
     */
    public static float tryReuseQuadSize(SingleQuadParticle particle, float tick) {
        if (particle == lastExtractedParticle && tick == lastExtractedTick && Thread.currentThread() == renderThread) {
            lastExtractedParticle = null;
            return lastExtractedQuadSize;
        }
        return Float.NaN;
    }
    private static int resolveSheetIndex(SingleQuadParticle.Layer layer) {
        for (int i = 0; i < SHEETS.length; i++) {
            SingleQuadParticle.Layer slot = SHEETS[i];
            if (slot == null) {
                SHEETS[i] = layer;
                return i;
            }
            if (slot == layer) {
                return i;
            }
        }
        return -1; // Unknown sheets beyond the fixed table retain vanilla behavior.
    }

    /**
     * Redirect target for {@code BlockPos.containing(DDD)} inside {@code Particle.getLightCoords}.
     * On a per-particle cache hit (when no foreign mixins hook {@code Particle}), reuses
     * {@link #LIGHT_POS} populated with the particle's real floored coordinates so local slot 2
     * stays exact while allocating nothing; on a miss (or under foreign {@code Particle} mixins),
     * returns an invocation-owned immutable {@code BlockPos} so nested/reentrant lookups can never
     * clobber an outer call's coordinates.
     */
    public static BlockPos acquireLightPos(Particle particle, ClientLevel level, double x, double y, double z) {
        if (extracting && level != null && level == frameLevel && frameLightmapCache
                && Thread.currentThread() == renderThread && isParticleClassClean()
                && particle instanceof ParticleOcclusionCacheAccess cache) {
            int bx = Mth.floor(x), by = Mth.floor(y), bz = Mth.floor(z);
            if (cachedLightState(cache, lightEpoch, bx, by, bz) != 0L) {
                return LIGHT_POS.set(bx, by, bz);
            }
            return new BlockPos(bx, by, bz);
        }
        return BlockPos.containing(x, y, z);
    }

    /**
     * Redirect target for {@code ClientLevel.hasChunkAt(BlockPos)} inside
     * {@code Particle.getLightCoords}. Preserves exact loaded vs. unloaded branch parity across
     * the per-particle cache, 1-entry MRU, and 4096-entry table so unloaded chunks always take
     * vanilla's unloaded branch without calling {@code LightCoordsUtil.getLightCoords}.
     */
    public static boolean hasChunkOrCacheHit(Particle particle, ClientLevel level, BlockPos pos) {
        if (extracting && level != null && level == frameLevel && frameLightmapCache
                && Thread.currentThread() == renderThread) {
            long epoch = lightEpoch;
            int bx = pos.getX(), by = pos.getY(), bz = pos.getZ();
            ParticleOcclusionCacheAccess cache = particle instanceof ParticleOcclusionCacheAccess c ? c : null;
            long st = cachedLightState(cache, epoch, bx, by, bz);
            if (st != 0L) {
                return (st & 1L) != 0L;
            }
            if (lastLightMruEpoch == epoch && lastLightMruBx == bx && lastLightMruBy == by && lastLightMruBz == bz) {
                if (cache != null) {
                    cache.ephemera$setLightCache((epoch << 1) | (lastLightMruLoaded ? 1L : 0L), bx, by, bz, lastLightMruValue);
                }
                return lastLightMruLoaded;
            }
            long key = BlockPos.asLong(bx, by, bz);
            int s = (int) (key ^ key >>> 31 ^ key >>> 47) & 4095;
            long est = LIGHT_EPOCHS[s];
            if ((est >>> 1) == epoch && LIGHT_KEYS[s] == key
                    && LIGHT_XS[s] == bx && LIGHT_YS[s] == by && LIGHT_ZS[s] == bz) {
                boolean loaded = (est & 1L) != 0L;
                int val = LIGHT_VALUES[s];
                lastLightMruEpoch = epoch;
                lastLightMruLoaded = loaded;
                lastLightMruBx = bx;
                lastLightMruBy = by;
                lastLightMruBz = bz;
                lastLightMruValue = val;
                if (cache != null) {
                    cache.ephemera$setLightCache(est, bx, by, bz, val);
                }
                return loaded;
            }
            if (!level.hasChunkAt(pos)) {
                if (lightEpoch == epoch) {
                    long unloadedState = epoch << 1;
                    LIGHT_KEYS[s] = key; LIGHT_EPOCHS[s] = unloadedState; LIGHT_VALUES[s] = UNLOADED_LIGHT;
                    LIGHT_XS[s] = bx; LIGHT_YS[s] = by; LIGHT_ZS[s] = bz;
                    lastLightMruEpoch = epoch;
                    lastLightMruLoaded = false;
                    lastLightMruBx = bx;
                    lastLightMruBy = by;
                    lastLightMruBz = bz;
                    lastLightMruValue = UNLOADED_LIGHT;
                    if (cache != null) {
                        cache.ephemera$setLightCache(unloadedState, bx, by, bz, UNLOADED_LIGHT);
                    }
                }
                return false;
            }
            return true;
        }
        return level.hasChunkAt(pos);
    }

    /** Redirect target for {@code LightCoordsUtil.getLightCoords} inside {@code Particle.getLightCoords}. */
    public static int getCachedLightCoords(Particle particle, BlockAndLightGetter level, BlockPos pos, float partialTick) {
        int base;
        if (extracting && level != null && level == frameLevel && frameLightmapCache
                && Thread.currentThread() == renderThread) {
            long epoch = lightEpoch;
            int bx = pos.getX(), by = pos.getY(), bz = pos.getZ();
            ParticleOcclusionCacheAccess cache = particle instanceof ParticleOcclusionCacheAccess c ? c : null;
            if ((cachedLightState(cache, epoch, bx, by, bz) & 1L) != 0L) {
                base = cache.ephemera$lightValue();
            } else if (lastLightMruEpoch == epoch && lastLightMruLoaded
                    && lastLightMruBx == bx && lastLightMruBy == by && lastLightMruBz == bz) {
                if (cache != null) {
                    cache.ephemera$setLightCache((epoch << 1) | 1L, bx, by, bz, lastLightMruValue);
                }
                base = lastLightMruValue;
            } else {
                int value = LightCoordsUtil.getLightCoords(level, pos);
                if (lightEpoch == epoch) {
                    long key = BlockPos.asLong(bx, by, bz);
                    int s = (int) (key ^ key >>> 31 ^ key >>> 47) & 4095;
                    long loadedState = (epoch << 1) | 1L;
                    LIGHT_KEYS[s] = key; LIGHT_EPOCHS[s] = loadedState; LIGHT_VALUES[s] = value;
                    LIGHT_XS[s] = bx; LIGHT_YS[s] = by; LIGHT_ZS[s] = bz;
                    lastLightMruEpoch = epoch;
                    lastLightMruLoaded = true;
                    lastLightMruBx = bx;
                    lastLightMruBy = by;
                    lastLightMruBz = bz;
                    lastLightMruValue = value;
                    if (cache != null) {
                        cache.ephemera$setLightCache(loadedState, bx, by, bz, value);
                    }
                }
                base = value;
            }
        } else {
            base = LightCoordsUtil.getLightCoords(level, pos);
        }
        // Apply dynamic/held light AFTER the static block-light cache so moving lights never pollute cached cells.
        if (DynamicLightTracker.hasActiveEmitters() && Thread.currentThread() == renderThread) {
            double dx, dy, dz;
            if (particle instanceof ParticleAccessor p) {
                double xo = p.ephemera$xo();
                double yo = p.ephemera$yo();
                double zo = p.ephemera$zo();
                dx = xo + (p.ephemera$x() - xo) * partialTick;
                dy = yo + (p.ephemera$y() - yo) * partialTick;
                dz = zo + (p.ephemera$z() - zo) * partialTick;
            } else {
                dx = pos.getX() + 0.5;
                dy = pos.getY() + 0.5;
                dz = pos.getZ() + 0.5;
            }
            return DynamicLightTracker.applyAt(dx, dy, dz, base, partialTick);
        }
        return base;
    }

    /**
     * Direct render-thread lightmap lookup at uninterpolated particle coordinates {@code (px, py, pz)}
     * matching {@code Particle.getLightCoords(float)} exactly. Cold lookups on the vanilla level
     * read the scratch position synchronously and use a separate position from the redirects.
     *
     * <p>The body keeps only the per-particle-cache and MRU checks inline ({@code dense_world_crowd}
     * is C2 code-size sensitive): the 4096-slot table probe and the synchronous level read live in
     * {@link #lightSlowLoad}, whose branch is profiled as rarely executed so C2 applies its
     * small-method limit there instead of fusing the level-read tail into the hot loop.
     */
    private static int lightDirectRenderThread(ParticleOcclusionCacheAccess cache, ClientLevel level,
                                               long epoch, double px, double py, double pz) {
        int bx = fastFloor(px), by = fastFloor(py), bz = fastFloor(pz);
        if (cache != null) {
            int hit = cache.ephemera$cachedLight(epoch, bx, by, bz);
            if (hit >= 0) {
                return hit;
            }
        }
        if (lastLightMruEpoch == epoch && lastLightMruBx == bx && lastLightMruBy == by && lastLightMruBz == bz) {
            int val = lastLightMruValue;
            if (cache != null) {
                cache.ephemera$setLightCache((epoch << 1) | (lastLightMruLoaded ? 1L : 0L), bx, by, bz, val);
            }
            return val;
        }
        return lightSlowLoad(cache, level, epoch, bx, by, bz);
    }

    /** Cold tail of {@link #lightDirectRenderThread}: table probe, synchronous level read, writebacks. */
    private static int lightSlowLoad(ParticleOcclusionCacheAccess cache, ClientLevel level,
                                     long epoch, int bx, int by, int bz) {
        long key = BlockPos.asLong(bx, by, bz);
        int s = (int) (key ^ key >>> 31 ^ key >>> 47) & 4095;
        long est = LIGHT_EPOCHS[s];
        int value;
        boolean loaded;
        if ((est >>> 1) == epoch && LIGHT_KEYS[s] == key
                && LIGHT_XS[s] == bx && LIGHT_YS[s] == by && LIGHT_ZS[s] == bz) {
            loaded = (est & 1L) != 0L;
            value = LIGHT_VALUES[s];
        } else {
            BlockPos pos = level.getClass() == ClientLevel.class && isParticleClassClean()
                ? DIRECT_LIGHT_POS.set(bx, by, bz) : new BlockPos(bx, by, bz);
            loaded = level.hasChunkAt(pos);
            value = loaded ? LightCoordsUtil.getLightCoords(level, pos) : UNLOADED_LIGHT;
            if (lightEpoch != epoch) {
                return value;
            }
            LIGHT_KEYS[s] = key;
            LIGHT_EPOCHS[s] = (epoch << 1) | (loaded ? 1L : 0L);
            LIGHT_VALUES[s] = value;
            LIGHT_XS[s] = bx; LIGHT_YS[s] = by; LIGHT_ZS[s] = bz;
        }
        lastLightMruEpoch = epoch;
        lastLightMruLoaded = loaded;
        lastLightMruBx = bx;
        lastLightMruBy = by;
        lastLightMruBz = bz;
        lastLightMruValue = value;
        if (cache != null) {
            cache.ephemera$setLightCache((epoch << 1) | (loaded ? 1L : 0L), bx, by, bz, value);
        }
        return value;
    }

    /**
     * Single-pass hoisted render-thread extraction loop for {@code QuadParticleGroup.extractRenderState}.
     * Eliminates per-particle {@code Thread.currentThread()}, double class checks, and multiple mixin
     * hook dispatches while preserving queue iteration order, vanilla point tests for non-standard
     * particles, virtual {@code SingleQuadParticle.extract} under conflicting particle mods, and
     * vanilla's exact {@code ReportedException} crash boundary. When no foreign mixins or particle
     * mods touch {@code SingleQuadParticle}/{@code Particle}/{@code QuadParticleRenderState}, standard
     * vanilla particles emit directly into {@code QuadParticleRenderState.add} using hoisted camera
     * rotation, per-particle cached occlusion, and uninterpolated block lighting.
     *
     * @return {@code true} if handled, or {@code false} to delegate to vanilla (off-thread, nested, or disabled)
     */
    public static boolean extractQuadGroupFast(
        Queue<SingleQuadParticle> particles,
        QuadParticleRenderState state,
        ParticleRenderType particleType,
        Frustum frustum,
        Camera camera,
        float tick
    ) {
        return extractQuadGroupFast(particles, state, particleType, frustum, camera, tick, null);
    }

    /**
     * As above, with the group's tick snapshot. The first extraction after a tick runs the
     * per-particle path; the next one builds the snapshot and later ones only cull from it (see
     * {@link ParticleSnapshotState}).
     */
    public static boolean extractQuadGroupFast(
        Queue<SingleQuadParticle> particles,
        QuadParticleRenderState state,
        ParticleRenderType particleType,
        Frustum frustum,
        Camera camera,
        float tick,
        @Nullable ParticleGpuSnapshot snapshot
    ) {
        if (Thread.currentThread() != renderThread || !extracting || !frameCulling || camera == null || groupDepth != 0) {
            return false;
        }
        if (particles.isEmpty()) {
            return true;
        }
        groupDepth = 1;
        lastExtractedParticle = null;
        try {
            try {
                prepareGroupContext(frustum, camera);
            } catch (Throwable t) {
                throw particleCrash(t, particles.peek(), particleType);
            }
            ParticleSnapshotState.Mode mode = snapshotMode(snapshot, particles, state);
            if (mode == ParticleSnapshotState.Mode.BUILD) {
                buildSnapshotLoop(particles, state, particleType, frustum, camera, tick, snapshot);
            } else if (mode == ParticleSnapshotState.Mode.REUSE) {
                reuseSnapshotLoop(state, particleType, frustum, camera, tick, snapshot);
            } else {
                extractQuadGroupLoop(particles, state, particleType, frustum, camera, tick);
            }
            return true;
        } finally {
            lastExtractedParticle = null;
            grpFastCube = null;
            grpCachedLevel = null;
            groupDepth = 0;
        }
    }

    /** Hoists per-group camera, frustum planes, occlusion snapshot, and rotation once before the particle loop. */
    private static void prepareGroupContext(Frustum frustum, Camera camera) {
        boolean sameCamera = camera == frameCamera;
        var camPos = camera.position();
        if (sameCamera && camPos.x == frameCamX && camPos.y == frameCamY && camPos.z == frameCamZ) {
            grpCamX = frameCamX; grpCamY = frameCamY; grpCamZ = frameCamZ;
            grpFwdX = frameFwdX; grpFwdY = frameFwdY; grpFwdZ = frameFwdZ;
            grpDepthCheck = frameDepthCheck;
            grpDepthFar = frameDepthFar;
            grpOccReady = frameOcclusionReady;
        } else {
            grpCamX = camPos.x; grpCamY = camPos.y; grpCamZ = camPos.z;
            var fwd = camera.forwardVector();
            grpFwdX = fwd.x(); grpFwdY = fwd.y(); grpFwdZ = fwd.z();
            boolean depth = camera.getCapturedFrustum() == null && !camera.isPanoramicMode();
            grpDepthCheck = depth;
            grpDepthFar = depth ? ((CameraDepthAccessor) camera).ephemera$depthFar() : 0f;
            grpOccReady = frameOcclusion && EntityOcclusionManager.isReadyForParticles(camera);
        }
        FrustumFastCube fastCube = (sameCamera && frustum == frameFrustum)
            ? frameFastFrustum
            : (frustum instanceof FrustumFastCube fc ? fc : null);
        grpFastCube = fastCube;
        if (fastCube != null && frustum != null && frustum.getClass() == Frustum.class && isFrustumSnapshotAllowed()) {
            fastCube.ephemera$copyPlanes(GROUP_FRUSTUM_CAM, GROUP_FRUSTUM_PLANES);
            grpFCamX = GROUP_FRUSTUM_CAM[0];
            grpFCamY = GROUP_FRUSTUM_CAM[1];
            grpFCamZ = GROUP_FRUSTUM_CAM[2];
            grpPlanesLoaded = true;
        } else {
            grpPlanesLoaded = false;
        }
        if (grpOccReady) {
            refreshOccSnapshot();
        } else {
            grpOccSnapshotValid = false;
        }
        boolean inline = isInlineExtractAllowed();
        grpInlineExtract = inline;
        grpDirectLight = inline && frameLightmapCache && frameLevel != null && isDirectLightAllowed();
        grpDynamicLights = DynamicLightTracker.hasActiveEmitters();
        grpDynamicLightEpoch = DynamicLightTracker.epoch();
        grpCachedLevel = frameLevel;
        if (inline) {
            Quaternionfc camRot = camera.rotation();
            grpCamQx = camRot.x(); grpCamQy = camRot.y(); grpCamQz = camRot.z(); grpCamQw = camRot.w();
        }
    }

    private static void refreshOccSnapshot() {
        long epoch = EntityOcclusionManager.particleOccEpoch();
        double cx = EntityOcclusionManager.particleOccCamX();
        double cz = EntityOcclusionManager.particleOccCamZ();
        grpOccEpoch = epoch;
        grpOccTerrainStamp = EntityOcclusionManager.terrainStamp();
        grpOccCamX = cx;
        grpOccCamY = EntityOcclusionManager.particleOccCamY();
        grpOccCamZ = cz;
        grpOccAnchorX = EntityOcclusionManager.particleOccAnchorX();
        grpOccAnchorY = EntityOcclusionManager.particleOccAnchorY();
        grpOccAnchorZ = EntityOcclusionManager.particleOccAnchorZ();
        grpOccLastResult = -1;
        grpOccSnapshotValid = EntityOcclusionManager.isParticleOccSnapshotValid(epoch, cx, cz);
    }

    /**
     * Compact, low-register-pressure hot loop for standard particles so HotSpot C2 compiles it once
     * at Tier 4 without register spilling or uncommon-trap deoptimization storms. Every cold path
     * (first-time class flag resolution, non-standard particles, custom rotations, virtual fallback,
     * crash reporting) lives in a dedicated out-of-line helper.
     */
    private static void extractQuadGroupLoop(
        Queue<SingleQuadParticle> particles,
        QuadParticleRenderState state,
        ParticleRenderType particleType,
        Frustum frustum,
        Camera camera,
        float tick
    ) {
        final double camX = grpCamX, camY = grpCamY, camZ = grpCamZ;
        final float fwdX = grpFwdX, fwdY = grpFwdY, fwdZ = grpFwdZ;
        final boolean depthCheck = grpDepthCheck;
        final float depthFar = grpDepthFar;
        final boolean planesLoaded = grpPlanesLoaded;
        final float[] planes = GROUP_FRUSTUM_PLANES;
        final double fCamX = grpFCamX, fCamY = grpFCamY, fCamZ = grpFCamZ;
        final boolean occReady = grpOccReady;
        final boolean inlineExtract = grpInlineExtract;
        final QuadParticleStateDirectAccess directState = (inlineExtract && state instanceof QuadParticleStateDirectAccess ds) ? ds : null;
        final int maxPerSheet = frameMaxPerSheet;
        final boolean limited = frameMaxDistanceSq != Double.POSITIVE_INFINITY;
        final int[] sheetCounts = SHEET_COUNTS;
        SingleQuadParticle.Layer lastLayer = lastSheetLayer;
        int lastIdx = lastSheetIdx;
        SingleQuadParticle.Layer emitLayer0 = null, emitLayer1 = null;
        QuadParticleStorageAccess emitStorage0 = null, emitStorage1 = null;
        int emitAdded = 0;

        try {
            for (SingleQuadParticle particle : particles) {
                ParticleOcclusionCacheAccess cache = particle instanceof ParticleOcclusionCacheAccess c ? c : null;
                short flags = cache != null ? cache.ephemera$quadFlags() : 0;
                if (flags >= 0) {
                    flags = resolveParticleFlags(particle, cache);
                }
                if ((flags & FLAG_STANDARD) == 0) {
                    if (emitAdded != 0) {
                        directState.ephemera$addParticleCount(emitAdded);
                        emitAdded = 0;
                    }
                    extractNonStandard(particle, state, particleType, frustum, camera, tick);
                    continue;
                }
                try {
                    ParticleAccessor p = (ParticleAccessor) particle;
                    double xo = p.ephemera$xo();
                    double yo = p.ephemera$yo();
                    double zo = p.ephemera$zo();
                    double px = p.ephemera$x();
                    double py = p.ephemera$y();
                    double pz = p.ephemera$z();
                    double x = xo + (px - xo) * tick;
                    double y = yo + (py - yo) * tick;
                    double z = zo + (pz - zo) * tick;
                    SingleQuadParticleAccessor sqp = (SingleQuadParticleAccessor) particle;
                    float quadSize = (inlineExtract && (flags & FLAG_VANILLA_QUAD_SIZE) != 0)
                        ? sqp.ephemera$quadSize()
                        : particle.getQuadSize(tick);
                    double radius = Math.abs(quadSize) * 1.415 + 0.125;
                    if (!Double.isFinite(x + y + z + radius)) {
                        if (emitAdded != 0) {
                            directState.ephemera$addParticleCount(emitAdded);
                            emitAdded = 0;
                        }
                        extractVirtual(particle, state, camera, tick, Float.NaN);
                        continue;
                    }
                    if (limited && tooFar(p)) {
                        continue;
                    }
                    double depthForOcc = Double.NaN;
                    if (depthCheck) {
                        double depth = (x - camX) * fwdX + (y - camY) * fwdY + (z - camZ) * fwdZ;
                        if (depth < -radius || depth > depthFar + radius * 3.0 + 16.0) {
                            continue;
                        }
                        depthForOcc = depth;
                    }
                    if (planesLoaded) {
                        if (!intersectsPlanes(planes, (float) (x - fCamX), (float) (y - fCamY), (float) (z - fCamZ), (float) radius)) {
                            continue;
                        }
                    } else if (!intersectsFrustumSlow(frustum, x, y, z, radius)) {
                        continue;
                    }
                    if (occReady && isParticleOccluded(particle, cache, x, y, z, radius, depthForOcc)) {
                        continue;
                    }
                    SingleQuadParticle.Layer layer = cache != null ? (SingleQuadParticle.Layer) cache.ephemera$constLayer() : null;
                    if (layer == null) {
                        layer = resolveLayer(sqp, cache, flags, inlineExtract);
                    }
                    if (maxPerSheet > 0) {
                        if (layer == lastLayer && lastIdx >= 0) {
                            if (sheetCounts[lastIdx]++ >= maxPerSheet) {
                                continue;
                            }
                        } else {
                            int idx = resolveSheetIndex(layer);
                            if (idx >= 0) {
                                lastLayer = layer;
                                lastIdx = idx;
                                if (sheetCounts[idx]++ >= maxPerSheet) {
                                    continue;
                                }
                            }
                        }
                    }
                    if (inlineExtract && (flags & FLAG_INLINE_CLASS_CLEAN) != 0) {
                        if (directState != null) {
                            QuadParticleStorageAccess storage;
                            if (layer == emitLayer0 && emitStorage0 != null) {
                                storage = emitStorage0;
                            } else if (layer == emitLayer1 && emitStorage1 != null) {
                                storage = emitStorage1;
                            } else {
                                Object raw = directState.ephemera$storageForLayer(layer);
                                if (raw instanceof QuadParticleStorageAccess s) {
                                    emitLayer1 = emitLayer0;
                                    emitStorage1 = emitStorage0;
                                    emitLayer0 = layer;
                                    emitStorage0 = s;
                                    storage = s;
                                } else {
                                    storage = null;
                                }
                            }
                            if (storage != null) {
                                emitInlineDirect(particle, cache, storage, camera, tick, flags, quadSize, x, y, z, px, py, pz);
                                emitAdded++;
                                continue;
                            }
                        }
                        if (emitAdded != 0) {
                            directState.ephemera$addParticleCount(emitAdded);
                            emitAdded = 0;
                        }
                        emitInline(particle, cache, state, camera, tick, flags, layer, quadSize, x, y, z, px, py, pz);
                    } else {
                        if (emitAdded != 0) {
                            directState.ephemera$addParticleCount(emitAdded);
                            emitAdded = 0;
                        }
                        extractVirtual(particle, state, camera, tick, quadSize);
                    }
                } catch (Throwable t) {
                    throw particleCrash(t, particle, particleType);
                }
            }
        } finally {
            if (emitAdded != 0) {
                directState.ephemera$addParticleCount(emitAdded);
            }
            lastSheetLayer = lastLayer;
            lastSheetIdx = lastIdx;
        }
    }

    /** Cold per-particle one-time class flag resolution (cached on the particle instance for its lifetime). */
    private static short resolveParticleFlags(SingleQuadParticle particle, ParticleOcclusionCacheAccess cache) {
        Class<?> cls = particle.getClass();
        short flags;
        if (cls == lastQuadClass0) {
            flags = lastQuadFlags0;
        } else if (cls == lastQuadClass1) {
            Class<?> tmpC = lastQuadClass0; lastQuadClass0 = lastQuadClass1; lastQuadClass1 = tmpC;
            short tmpF = lastQuadFlags0; lastQuadFlags0 = lastQuadFlags1; lastQuadFlags1 = tmpF;
            flags = lastQuadFlags0;
        } else {
            flags = QUAD_FLAGS.get(cls);
            lastQuadClass1 = lastQuadClass0; lastQuadFlags1 = lastQuadFlags0;
            lastQuadClass0 = cls; lastQuadFlags0 = flags;
        }
        if (cache != null) {
            cache.ephemera$setQuadFlags(flags);
        }
        return flags;
    }

    private static SingleQuadParticle.Layer resolveLayer(
        SingleQuadParticleAccessor sqp,
        ParticleOcclusionCacheAccess cache,
        short flags,
        boolean inlineExtract
    ) {
        SingleQuadParticle.Layer layer = sqp.ephemera$layer();
        if (inlineExtract && cache != null && (flags & FLAG_CONST_LAYER) != 0) {
            cache.ephemera$setConstLayer(layer);
        }
        return layer;
    }

    /**
     * Short-circuiting 6-plane frustum cube test reading the L1-resident group plane snapshot.
     * Tests LEFT (5..9), RIGHT (10..14), BOTTOM (15..19), TOP (20..24) before NEAR (0..4) and
     * FAR (25..29) because the preceding {@code depthCheck} already rejected behind-camera and
     * beyond-far particles. Uses balanced inline FP arithmetic rather than {@code org.joml.Math.fma}
     * (24 non-intrinsic wrapper calls blew C2's inlining budget at plane 4, causing 12 out-of-line
     * calls per particle = 7-8% of Render thread time in JFR).
     */
    static boolean intersectsPlanes(float[] p, float fx, float fy, float fz, float fr) {
        return (p[5] * fx + p[6] * fy) + ((p[7] * fz + p[9] * fr) + p[8]) >= 0f
            && (p[10] * fx + p[11] * fy) + ((p[12] * fz + p[14] * fr) + p[13]) >= 0f
            && (p[15] * fx + p[16] * fy) + ((p[17] * fz + p[19] * fr) + p[18]) >= 0f
            && (p[20] * fx + p[21] * fy) + ((p[22] * fz + p[24] * fr) + p[23]) >= 0f
            && (p[0] * fx + p[1] * fy) + ((p[2] * fz + p[4] * fr) + p[3]) >= 0f
            && (p[25] * fx + p[26] * fy) + ((p[27] * fz + p[29] * fr) + p[28]) >= 0f;
    }

    /** Cold fallback when frustum planes could not be snapshotted (foreign frustum mixin or subclass). */
    private static boolean intersectsFrustumSlow(Frustum frustum, double x, double y, double z, double radius) {
        FrustumFastCube fastCube = grpFastCube;
        if (fastCube != null) {
            return fastCube.ephemera$intersectsCube(x, y, z, radius);
        }
        if (frustum.pointInFrustum(x, y, z)) {
            return true;
        }
        int res = ((FrustumAccessor) frustum).ephemera$cube(
            x - radius, y - radius, z - radius, x + radius, y + radius, z + radius);
        return res == -1 || res == -2;
    }

    /** Per-particle cached occlusion check with fast visible short-circuit, group cell MRU, and pre-checked fallback. */
    private static boolean isParticleOccluded(
        SingleQuadParticle particle,
        ParticleOcclusionCacheAccess cache,
        double x, double y, double z, double radius, double depthForOcc
    ) {
        if (!grpOccSnapshotValid) {
            refreshOccSnapshot();
        }
        if (grpOccSnapshotValid) {
            int bx = fastFloor(x), by = fastFloor(y), bz = fastFloor(z);
            if (((bx + 30_000_063) | (30_000_063 - bx)
                    | (bz + 30_000_063) | (30_000_063 - bz)
                    | (by + 2047) | (2047 - by)) < 0) {
                return false;
            }
            long cellKey = ParticleCellOcclusion.packCellKey(bx, by, bz);
            // Fast path: a cached VISIBLE (0) proof cannot become occluded under any radius or
            // near-camera fail-open guard, so bypass all distance math and static MRU stores.
            int hit = cache != null ? cache.ephemera$cachedOcc(grpOccEpoch, cellKey) : -1;
            if (hit == 0) {
                return false;
            }
            if (hit < 0) {
                int lastRes = grpOccLastResult;
                if (lastRes >= 0 && grpOccLastKey == cellKey) {
                    if (lastRes == 0) {
                        if (cache != null) {
                            cache.ephemera$setOccCache(cellKey, grpOccEpoch << 1);
                        }
                        return false;
                    }
                    hit = 1;
                }
            }
            if (!(radius >= 0.0 && radius <= 0.5)) {
                return false;
            }
            double odx = x - grpOccCamX, odz = z - grpOccCamZ;
            if (odx * odx + odz * odz > EntityOcclusionManager.PARTICLE_OCCLUSION_MAX_HORIZ_SQ) {
                return false;
            }
            if (!(depthForOcc >= ParticleCellOcclusion.SAFE_DEPTH_SKIP_THRESHOLD)) {
                double ody = y - grpOccCamY;
                if (odx * odx + ody * ody + odz * odz < 9.0) {
                    return false;
                }
                double adx = x - grpOccAnchorX, ady = y - grpOccAnchorY, adz = z - grpOccAnchorZ;
                if (adx * adx + ady * ady + adz * adz < ParticleCellOcclusion.NEAR_ANCHOR_DIST_SQ) {
                    return false;
                }
            }
            if (hit == 1) {
                return true;
            }
            int res = EntityOcclusionManager.particleOccludedCellPrechecked(cache, bx, by, bz, cellKey);
            if ((res & 2) != 0) {
                grpOccLastKey = cellKey;
                grpOccLastResult = res & 1;
            }
            return (res & 1) != 0;
        }
        if (!(radius >= 0.0 && radius <= 0.5
                && Math.abs(x) < 30_000_064.0 && Math.abs(y) < 2048.0 && Math.abs(z) < 30_000_064.0)) {
            return false;
        }
        return EntityOcclusionManager.particleOccludedFast(particle, x, y, z, radius, depthForOcc);
    }

    /** Direct flat-array quad emission: bypasses 16-arg {@code state.add} and 14-arg {@code Storage.add}. */
    private static void emitInlineDirect(
        SingleQuadParticle particle,
        ParticleOcclusionCacheAccess cache,
        QuadParticleStorageAccess storage,
        Camera camera,
        float tick,
        short flags,
        float quadSize,
        double x, double y, double z,
        double px, double py, double pz
    ) {
        SingleQuadParticleAccessor sqp = (SingleQuadParticleAccessor) particle;
        float qx, qy, qz, qw;
        float roll = sqp.ephemera$roll();
        if ((flags & FLAG_VANILLA_FACING) != 0 && roll == 0.0f) {
            qx = grpCamQx; qy = grpCamQy; qz = grpCamQz; qw = grpCamQw;
        } else {
            Quaternionf rot = computeNonDefaultRotation(particle, sqp, camera, tick, flags, roll);
            qx = rot.x; qy = rot.y; qz = rot.z; qw = rot.w;
        }
        int light;
        byte xform = (byte) ((flags >>> 8) & 0x7F);
        if (xform == XFORM_FULLBRIGHT) {
            light = FULLBRIGHT_LIGHT;
        } else {
            ParticleAccessor p = (ParticleAccessor) particle;
            if (grpDirectLight && (flags & (FLAG_VANILLA_LIGHT | FLAG_INLINE_LIGHT)) != 0
                    && p.ephemera$level() == grpCachedLevel) {
                int base = lightDirectRenderThread(cache, grpCachedLevel, lightEpoch, px, py, pz);
                if (xform == XFORM_NONE && !grpDynamicLights) {
                    light = base;
                } else {
                    light = applyLightModifiers(p, xform, tick, base, x, y, z);
                }
            } else {
                light = p.ephemera$lightCoords(tick);
            }
        }
        float a = sqp.ephemera$alpha(), r = sqp.ephemera$rCol(), g = sqp.ephemera$gCol(), b = sqp.ephemera$bCol();
        int color = (a == 1.0f && r == 1.0f && g == 1.0f && b == 1.0f)
            ? 0xFFFFFFFF
            : ARGB.colorFromFloat(a, r, g, b);
        float u0, u1, v0, v1;
        TextureAtlasSprite spr;
        if ((flags & FLAG_VANILLA_UV) != 0
                && (spr = sqp.ephemera$sprite()) != null
                && spr.getClass() == TextureAtlasSprite.class) {
            u0 = spr.getU0(); u1 = spr.getU1(); v0 = spr.getV0(); v1 = spr.getV1();
        } else {
            u0 = sqp.ephemera$u0(); u1 = sqp.ephemera$u1(); v0 = sqp.ephemera$v0(); v1 = sqp.ephemera$v1();
        }
        int idx = storage.ephemera$count();
        if (idx >= storage.ephemera$capacity()) {
            storage.ephemera$grow();
        }
        int fOff = idx * 12;
        float[] fv = storage.ephemera$floatValues();
        // Write upper bound first so C2 collapses all 12 float array bounds checks into one.
        fv[fOff + 11] = v1;
        fv[fOff]      = (float) (x - grpCamX);
        fv[fOff + 1]  = (float) (y - grpCamY);
        fv[fOff + 2]  = (float) (z - grpCamZ);
        fv[fOff + 3]  = qx;
        fv[fOff + 4]  = qy;
        fv[fOff + 5]  = qz;
        fv[fOff + 6]  = qw;
        fv[fOff + 7]  = quadSize;
        fv[fOff + 8]  = u0;
        fv[fOff + 9]  = u1;
        fv[fOff + 10] = v0;
        int iOff = idx << 1;
        int[] iv = storage.ephemera$intValues();
        iv[iOff + 1] = light;
        iv[iOff]     = color;
        storage.ephemera$setCount(idx + 1);
    }

    /** Fast inline quad emission fallback (first particle per layer or when direct storage access is absent). */
    private static void emitInline(
        SingleQuadParticle particle,
        ParticleOcclusionCacheAccess cache,
        QuadParticleRenderState state,
        Camera camera,
        float tick,
        short flags,
        SingleQuadParticle.Layer layer,
        float quadSize,
        double x, double y, double z,
        double px, double py, double pz
    ) {
        SingleQuadParticleAccessor sqp = (SingleQuadParticleAccessor) particle;
        float qx, qy, qz, qw;
        float roll = sqp.ephemera$roll();
        if ((flags & FLAG_VANILLA_FACING) != 0 && roll == 0.0f) {
            qx = grpCamQx; qy = grpCamQy; qz = grpCamQz; qw = grpCamQw;
        } else {
            Quaternionf rot = computeNonDefaultRotation(particle, sqp, camera, tick, flags, roll);
            qx = rot.x; qy = rot.y; qz = rot.z; qw = rot.w;
        }
        int light;
        byte xform = (byte) ((flags >>> 8) & 0x7F);
        if (xform == XFORM_FULLBRIGHT) {
            light = FULLBRIGHT_LIGHT;
        } else {
            ParticleAccessor p = (ParticleAccessor) particle;
            if (grpDirectLight && (flags & (FLAG_VANILLA_LIGHT | FLAG_INLINE_LIGHT)) != 0
                    && p.ephemera$level() == grpCachedLevel) {
                int base = lightDirectRenderThread(cache, grpCachedLevel, lightEpoch, px, py, pz);
                if (xform == XFORM_NONE && !grpDynamicLights) {
                    light = base;
                } else {
                    light = applyLightModifiers(p, xform, tick, base, x, y, z);
                }
            } else {
                light = p.ephemera$lightCoords(tick);
            }
        }
        float a = sqp.ephemera$alpha(), r = sqp.ephemera$rCol(), g = sqp.ephemera$gCol(), b = sqp.ephemera$bCol();
        int color = (a == 1.0f && r == 1.0f && g == 1.0f && b == 1.0f)
            ? 0xFFFFFFFF
            : ARGB.colorFromFloat(a, r, g, b);
        float u0, u1, v0, v1;
        TextureAtlasSprite spr;
        if ((flags & FLAG_VANILLA_UV) != 0
                && (spr = sqp.ephemera$sprite()) != null
                && spr.getClass() == TextureAtlasSprite.class) {
            u0 = spr.getU0(); u1 = spr.getU1(); v0 = spr.getV0(); v1 = spr.getV1();
        } else {
            u0 = sqp.ephemera$u0(); u1 = sqp.ephemera$u1(); v0 = sqp.ephemera$v0(); v1 = sqp.ephemera$v1();
        }
        state.add(
            layer,
            (float) (x - grpCamX), (float) (y - grpCamY), (float) (z - grpCamZ),
            qx, qy, qz, qw,
            quadSize,
            u0, u1, v0, v1,
            color,
            light
        );
    }

    private static Quaternionf computeNonDefaultRotation(
        SingleQuadParticle particle, SingleQuadParticleAccessor sqp,
        Camera camera, float tick, short flags, float roll
    ) {
        Quaternionf rot = RENDER_ROTATION;
        if ((flags & FLAG_VANILLA_FACING) != 0) {
            rot.set(grpCamQx, grpCamQy, grpCamQz, grpCamQw);
        } else {
            rot.identity();
            particle.getFacingCameraMode().setRotation(rot, camera, tick);
        }
        if (roll != 0.0f) {
            rot.rotateZ(Mth.lerp(tick, sqp.ephemera$oRoll(), roll));
        }
        return rot;
    }

    private static int applyLightModifiers(
        ParticleAccessor p, byte xform, float tick, int base, double x, double y, double z
    ) {
        if (xform != XFORM_WITH_BLOCK_15 && grpDynamicLights && LightCoordsUtil.smoothBlock(base) < 240) {
            base = DynamicLightTracker.applyAt(x, y, z, base, tick);
        }
        return xform == XFORM_NONE ? base : inlineLight(p, xform, tick, base);
    }

    private static void extractNonStandard(
        SingleQuadParticle particle, QuadParticleRenderState state, ParticleRenderType particleType,
        Frustum frustum, Camera camera, float tick
    ) {
        lastExtractedParticle = null;
        ParticleAccessor p = (ParticleAccessor) particle;
        if (tooFar(p) || !frustum.pointInFrustum(p.ephemera$x(), p.ephemera$y(), p.ephemera$z())) {
            return;
        }
        try {
            particle.extract(state, camera, tick);
        } catch (Throwable t) {
            throw particleCrash(t, particle, particleType);
        }
        grpOccSnapshotValid = false;
        lastExtractedParticle = null;
    }

    private static void extractVirtual(
        SingleQuadParticle particle, QuadParticleRenderState state, Camera camera, float tick, float quadSize
    ) {
        if (Float.isNaN(quadSize)) {
            lastExtractedParticle = null;
        } else {
            lastExtractedParticle = particle;
            lastExtractedTick = tick;
            lastExtractedQuadSize = quadSize;
        }
        particle.extract(state, camera, tick);
        if (!particle.getClass().getName().startsWith("net.minecraft.client.particle.")) {
            grpOccSnapshotValid = false;
        }
        lastExtractedParticle = null;
    }

    // --- Tick-snapshotted GPU particles ------------------------------------------------------------

    private static final int GPU_SIZE_FLAME = ParticleSnapshotLayout.TERM_FLAME_SIZE;
    private static final int GPU_LIGHT_FLAME = ParticleSnapshotLayout.TERM_FLAME_LIGHT;
    private static final int GPU_MAX_AGE = ParticleSnapshotLayout.MAX_TERM_AGE;
    private static final short GPU_REQUIRED_FLAGS = (short) (FLAG_STANDARD | FLAG_INLINE_CLASS_CLEAN
        | FLAG_VANILLA_FACING | FLAG_CONST_LAYER);
    /**
     * Classes whose UV overrides are fixed for the particle's lifetime, so a tick snapshot of
     * {@code getU0/getU1/getV0/getV1} matches every frame the CPU path would draw.
     * {@code TerrainParticle} reads a quarter of its final sprite at its final random offset.
     */
    private static final Set<String> GPU_STABLE_UV_CLASSES = Set.of("net.minecraft.client.particle.TerrainParticle");
    /**
     * Quad size kind per class: 1 for the inherited constant size, 2 for {@code FlameParticle}'s
     * {@code quadSize * (1 - f * f * 0.5)} curve (the shader evaluates it per frame), 0 otherwise.
     */
    private static final ClassValue<Integer> GPU_SIZE_KIND = new ClassValue<>() {
        @Override protected Integer computeValue(Class<?> type) {
            try {
                Class<?> declarer = type.getMethod("getQuadSize", float.class).getDeclaringClass();
                if (declarer == SingleQuadParticle.class) return 1;
                if ("net.minecraft.client.particle.FlameParticle".equals(declarer.getName())
                        && !ClientMixinIntrospection.hasForeignMethodHooks(declarer)) {
                    return 2;
                }
            } catch (ReflectiveOperationException ignored) {
                // Not eligible.
            }
            return 0;
        }
    };
    private static boolean[] gpuLayerMixed = new boolean[8];

    private static ParticleSnapshotState.Mode snapshotMode(
        @Nullable ParticleGpuSnapshot snapshot, Queue<SingleQuadParticle> particles, QuadParticleRenderState state
    ) {
        if (snapshot == null) {
            return ParticleSnapshotState.Mode.CPU;
        }
        boolean enabled = grpInlineExtract && grpDirectLight && grpCachedLevel != null
            && state instanceof QuadParticleStateDirectAccess && state instanceof ParticleGpuRunHolder
            && ParticleGpuFrame.drawHookPresent() && InstancingPolicy.particlesEnabled();
        if (!enabled && InstancingPolicy.TRACE) {
            InstancingPolicy.trace("particles: inline=" + grpInlineExtract + " directLight=" + grpDirectLight
                + " dynamicLights=" + grpDynamicLights + " drawHook=" + ParticleGpuFrame.drawHookPresent());
        }
        ParticleSnapshotState.Mode mode = snapshot.state.begin(
            ParticleGpuSnapshot.revision(), ParticleGpuSnapshot.generation(), EntityOcclusionManager.frameTimeNs(), enabled,
            TickSpreader.particlesSpread());
        if (mode == ParticleSnapshotState.Mode.REUSE && snapshot.queueSize != particles.size()) {
            // The queue only changes during ticks; anything else rebuilds rather than trusting the order.
            snapshot.state.invalidate();
            mode = ParticleSnapshotState.Mode.BUILD;
        }
        if (mode == ParticleSnapshotState.Mode.REUSE
                && (snapshot.dynamicLightEpoch != grpDynamicLightEpoch || snapshot.maxDistanceSq != frameMaxDistanceSq)) {
            // Records near a dynamic light stay on the CPU; a changed light set reclassifies them.
            // Particles beyond the draw distance are left out, so a new distance needs new records.
            snapshot.state.invalidate();
            mode = ParticleSnapshotState.Mode.BUILD;
        }
        return mode;
    }

    /**
     * GPU snapshot kind of {@code particle}: {@code -1} keeps the CPU path, otherwise the
     * {@link #GPU_SIZE_FLAME}/{@link #GPU_LIGHT_FLAME} bits the shader evaluates per frame.
     */
    private static int gpuKind(SingleQuadParticle particle, ParticleOcclusionCacheAccess cache, short flags) {
        if ((flags & GPU_REQUIRED_FLAGS) != GPU_REQUIRED_FLAGS) {
            return -1;
        }
        if ((flags & FLAG_VANILLA_UV) == 0 && !GPU_STABLE_UV_CLASSES.contains(particle.getClass().getName())) {
            return -1;
        }
        int sizeKind = GPU_SIZE_KIND.get(particle.getClass());
        if (sizeKind == 0 || (sizeKind == 1 && (flags & FLAG_VANILLA_QUAD_SIZE) == 0)) {
            return -1;
        }
        byte xform = (byte) ((flags >>> 8) & 0x7F);
        int kind = sizeKind == 2 ? GPU_SIZE_FLAME : 0;
        if (xform == XFORM_FLAME) {
            kind |= GPU_LIGHT_FLAME;
        } else if (xform == XFORM_NONE && (flags & FLAG_VANILLA_LIGHT) == 0) {
            return -1;
        }
        ParticleAccessor p = (ParticleAccessor) particle;
        if (xform != XFORM_FULLBRIGHT && p.ephemera$level() != grpCachedLevel) {
            return -1;
        }
        if (kind != 0) {
            int age = p.ephemera$age(), lifetime = p.ephemera$lifetime();
            if (age < 0 || age > GPU_MAX_AGE || lifetime <= 0 || lifetime > GPU_MAX_AGE) {
                return -1;
            }
        }
        double xo = p.ephemera$xo(), yo = p.ephemera$yo(), zo = p.ephemera$zo();
        double x = p.ephemera$x(), y = p.ephemera$y(), z = p.ephemera$z();
        if (!Double.isFinite(xo + yo + zo + x + y + z) || !ParticleSnapshotLayout.smallStep(xo, yo, zo, x, y, z)) {
            return -1;
        }
        float quadSize = ((SingleQuadParticleAccessor) particle).ephemera$quadSize();
        if (!Float.isFinite(quadSize)) {
            return -1;
        }
        if (grpDynamicLights && dynamicLightDependent(xform)
                && DynamicLightTracker.mightAffectSegment(xo, yo, zo, x, y, z)
                && LightCoordsUtil.smoothBlock(lightDirectRenderThread(cache, grpCachedLevel, lightEpoch, x, y, z)) < 240) {
            // The CPU path raises this particle's light per frame; keep it there.
            return -1;
        }
        return kind;
    }

    /**
     * True when {@link #applyLightModifiers} may pass this transform's base light through
     * {@link DynamicLightTracker#applyAt}. Fullbright particles never read the base light and
     * block-15 particles skip dynamic lights; flame and portal emission is added on top of it.
     */
    static boolean dynamicLightDependent(byte xform) {
        return xform != XFORM_FULLBRIGHT && xform != XFORM_WITH_BLOCK_15;
    }

    /** The size the CPU path would compute this frame for a snapshot record. */
    static float gpuQuadSize(float base, int kind, int age, int lifetime, float tick) {
        return (kind & GPU_SIZE_FLAME) == 0 ? base : ParticleSnapshotLayout.flameSize(base, age, lifetime, tick);
    }

    private static void buildSnapshotLoop(
        Queue<SingleQuadParticle> particles,
        QuadParticleRenderState state,
        ParticleRenderType particleType,
        Frustum frustum,
        Camera camera,
        float tick,
        ParticleGpuSnapshot snap
    ) {
        snap.beginBuild(grpCamX, grpCamY, grpCamZ, particles.size());
        boolean anyNonStandard = false;
        try {
            // Pass 1: a translucent layer with any CPU-only particle stays entirely on the CPU so its
            // blend order is exact; opaque layers may split freely.
            for (SingleQuadParticle particle : particles) {
                ParticleOcclusionCacheAccess cache = particle instanceof ParticleOcclusionCacheAccess c ? c : null;
                short flags = cache != null ? cache.ephemera$quadFlags() : 0;
                if (flags >= 0) {
                    flags = resolveParticleFlags(particle, cache);
                }
                if ((flags & FLAG_STANDARD) == 0) {
                    anyNonStandard = true;
                    continue;
                }
                int slot = snap.layerSlot(gpuLayer(particle, cache, flags));
                if (slot >= gpuLayerMixed.length) {
                    gpuLayerMixed = Arrays.copyOf(gpuLayerMixed, slot * 2 + 2);
                }
                if (gpuKind(particle, cache, flags) < 0) {
                    gpuLayerMixed[slot] = true;
                    if (InstancingPolicy.TRACE) {
                        InstancingPolicy.trace("particles: CPU-only " + particle.getClass().getName() + " flags=" + Integer.toHexString(flags & 0xFFFF));
                    }
                }
            }
            int layerCount = snap.layerCount;
            boolean[] layerGpu = snap.beginLayerFlags();
            for (int i = 0; i < layerCount; i++) {
                SingleQuadParticle.Layer layer = snap.layers[i];
                layerGpu[i] = (!layer.translucent() || (!gpuLayerMixed[i] && !anyNonStandard))
                    && InstancedGpu.particleLayerReady(layer);
                if (!layerGpu[i] && InstancingPolicy.TRACE) {
                    InstancingPolicy.trace("particles: CPU layer " + layer + " mixed=" + gpuLayerMixed[i] + " nonStandard=" + anyNonStandard);
                }
                gpuLayerMixed[i] = false;
            }
            int maxRecords = InstancedGpu.maxParticleRecords();
            for (SingleQuadParticle particle : particles) {
                ParticleOcclusionCacheAccess cache = particle instanceof ParticleOcclusionCacheAccess c ? c : null;
                short flags = cache != null ? cache.ephemera$quadFlags() : 0;
                if (flags >= 0) {
                    flags = resolveParticleFlags(particle, cache);
                }
                if ((flags & FLAG_STANDARD) != 0) {
                    SingleQuadParticle.Layer layer = gpuLayer(particle, cache, flags);
                    int slot = snap.layerSlot(layer);
                    int kind;
                    if (slot < layerCount && layerGpu[slot] && snap.recordCount() < maxRecords
                            && (kind = gpuKind(particle, cache, flags)) >= 0) {
                        if (tooFar((ParticleAccessor) particle)) continue;
                        addGpuRecord(snap, particle, cache, flags, kind, slot);
                        continue;
                    }
                }
                snap.addCpu(particle);
            }
        } catch (Throwable t) {
            snap.abandonBuild();
            throw t;
        }
        snap.finishBuild();
        snap.dynamicLightEpoch = grpDynamicLightEpoch;
        snap.maxDistanceSq = frameMaxDistanceSq;
        snap.state.built(ParticleGpuSnapshot.revision(), ParticleGpuSnapshot.generation(), EntityOcclusionManager.frameTimeNs());
        reuseSnapshotLoop(state, particleType, frustum, camera, tick, snap);
    }

    private static double square(double v) {
        return v * v;
    }

    /** Decided once per tick, so a particle cannot flicker between its snapshot and the direct path. */
    private static boolean tooFar(ParticleAccessor p) {
        return frameMaxDistanceSq != Double.POSITIVE_INFINITY
            && DrawDistanceLimits.hidesParticle(p.ephemera$x(), p.ephemera$y(), p.ephemera$z());
    }

    private static void reuseSnapshotLoop(
        QuadParticleRenderState state,
        ParticleRenderType particleType,
        Frustum frustum,
        Camera camera,
        float tick,
        ParticleGpuSnapshot snap
    ) {
        // A captured frustum is independent of the current projection. Keep the CPU test there.
        if (snap.recordCount() > 0 && grpDepthCheck && grpPlanesLoaded
                && SheetCaps.fits(snap.recordCount(), snap.cpuCount, frameQuadCount, frameMaxPerSheet)) {
            ParticleGpuRunHolder holder = (ParticleGpuRunHolder) state;
            int cpu = 0;
            for (int i = 0; i < snap.gpuLayerCount; i++) {
                // Register the first GPU occurrence in queue order, interleaved with CPU adds.
                while (cpu < snap.cpuBeforeLayer[i]) {
                    emitSnapshotCpu(snap, cpu++, state, particleType, frustum, camera, tick);
                }
                int slot = snap.firstGpuLayer[i];
                holder.ephemera$ensureLayer(snap.layers[slot]);
                submitRun(holder, ParticleGpuFrame.addLayer(snap, slot), snap, tick);
            }
            while (cpu < snap.cpuCount) {
                emitSnapshotCpu(snap, cpu++, state, particleType, frustum, camera, tick);
            }
            // Count submitted quads once, including those clipped later by the GPU.
            ((QuadParticleStateDirectAccess) state).ephemera$addParticleCount(snap.recordCount());
            return;
        }
        snap.beginFrameLists();
        int[] order = snap.order;
        SingleQuadParticle.Layer lastLayer = null;
        int lastIdx = -1;
        for (int k = 0, n = snap.orderCount; k < n; k++) {
            int entry = order[k];
            if (entry >= 0) {
                if (!gpuVisible(snap, entry, tick, frustum)) {
                    continue;
                }
                SingleQuadParticle.Layer layer = snap.layers[snap.recordLayer[entry]];
                if (layer != lastLayer) {
                    lastLayer = layer;
                    lastIdx = resolveSheetIndex(layer);
                }
                if (SheetCaps.admit(SHEET_COUNTS, lastIdx, frameMaxPerSheet)) {
                    markGpuVisible(snap, state, entry);
                }
                continue;
            }
            emitSnapshotCpu(snap, -1 - entry, state, particleType, frustum, camera, tick);
        }
        flushGpuRuns(snap, state, tick);
    }

    private static void emitSnapshotCpu(ParticleGpuSnapshot snap, int index, QuadParticleRenderState state,
            ParticleRenderType particleType, Frustum frustum, Camera camera, float tick) {
        SingleQuadParticle particle = snap.cpu[index];
        ParticleOcclusionCacheAccess cache = particle instanceof ParticleOcclusionCacheAccess c ? c : null;
        short flags = cache != null ? cache.ephemera$quadFlags() : 0;
        if (flags >= 0) {
            flags = resolveParticleFlags(particle, cache);
        }
        try {
            cpuParticle(particle, cache, flags, state, particleType, frustum, camera, tick);
        } catch (Throwable t) {
            snap.state.invalidate();
            throw t;
        }
    }

    private static SingleQuadParticle.Layer gpuLayer(SingleQuadParticle particle, ParticleOcclusionCacheAccess cache, short flags) {
        SingleQuadParticle.Layer layer = cache != null ? (SingleQuadParticle.Layer) cache.ephemera$constLayer() : null;
        return layer != null ? layer : resolveLayer((SingleQuadParticleAccessor) particle, cache, flags, true);
    }

    /** Writes the record with the light, color and UVs the CPU path would emit this tick. */
    private static int addGpuRecord(ParticleGpuSnapshot snap, SingleQuadParticle particle, ParticleOcclusionCacheAccess cache,
            short flags, int kind, int slot) {
        ParticleAccessor p = (ParticleAccessor) particle;
        SingleQuadParticleAccessor sqp = (SingleQuadParticleAccessor) particle;
        double px = p.ephemera$x(), py = p.ephemera$y(), pz = p.ephemera$z();
        byte xform = (byte) ((flags >>> 8) & 0x7F);
        int light;
        if (xform == XFORM_FULLBRIGHT) {
            light = FULLBRIGHT_LIGHT;
        } else {
            int base = lightDirectRenderThread(cache, grpCachedLevel, lightEpoch, px, py, pz);
            // Flame emission depends on the partial tick, so the shader adds it to the base light.
            // The other inlined transforms (block 15, portal fade) only read the tick-stable age.
            light = xform == XFORM_NONE || xform == XFORM_FLAME ? base : inlineLight(p, xform, 0f, base);
        }
        float a = sqp.ephemera$alpha(), r = sqp.ephemera$rCol(), g = sqp.ephemera$gCol(), b = sqp.ephemera$bCol();
        int color = (a == 1.0f && r == 1.0f && g == 1.0f && b == 1.0f) ? 0xFFFFFFFF : ARGB.colorFromFloat(a, r, g, b);
        TextureAtlasSprite spr = sqp.ephemera$sprite();
        float u0, u1, v0, v1;
        if ((flags & FLAG_VANILLA_UV) != 0 && spr != null && spr.getClass() == TextureAtlasSprite.class) {
            u0 = spr.getU0(); u1 = spr.getU1(); v0 = spr.getV0(); v1 = spr.getV1();
        } else {
            u0 = sqp.ephemera$u0(); u1 = sqp.ephemera$u1(); v0 = sqp.ephemera$v0(); v1 = sqp.ephemera$v1();
        }
        return snap.addRecord(particle, slot, p.ephemera$xo(), p.ephemera$yo(), p.ephemera$zo(), px, py, pz,
            sqp.ephemera$oRoll(), sqp.ephemera$roll(), sqp.ephemera$quadSize(), u0, u1, v0, v1, color, light,
            kind, p.ephemera$age(), p.ephemera$lifetime());
    }

    /** The CPU path's depth, frustum and occlusion tests for one snapshot record this frame. */
    private static boolean gpuVisible(ParticleGpuSnapshot snap, int record, float tick, Frustum frustum) {
        double xo = snap.xo[record], yo = snap.yo[record], zo = snap.zo[record];
        double x = xo + (snap.x[record] - xo) * tick;
        double y = yo + (snap.y[record] - yo) * tick;
        double z = zo + (snap.z[record] - zo) * tick;
        float quadSize = gpuQuadSize(snap.size[record], snap.kind[record], snap.age[record], snap.lifetime[record], tick);
        double radius = Math.abs(quadSize) * 1.415 + 0.125;
        double depthForOcc = Double.NaN;
        if (grpDepthCheck) {
            double depth = (x - grpCamX) * grpFwdX + (y - grpCamY) * grpFwdY + (z - grpCamZ) * grpFwdZ;
            if (depth < -radius || depth > grpDepthFar + radius * 3.0 + 16.0) {
                return false;
            }
            depthForOcc = depth;
        }
        if (grpPlanesLoaded) {
            if (!intersectsPlanes(GROUP_FRUSTUM_PLANES, (float) (x - grpFCamX), (float) (y - grpFCamY), (float) (z - grpFCamZ), (float) radius)) {
                return false;
            }
        } else if (!intersectsFrustumSlow(frustum, x, y, z, radius)) {
            return false;
        }
        if (grpOccReady) {
            SingleQuadParticle owner = snap.owner[record];
            ParticleOcclusionCacheAccess cache = owner instanceof ParticleOcclusionCacheAccess c ? c : null;
            return !isParticleOccluded(owner, cache, x, y, z, radius, depthForOcc);
        }
        return true;
    }

    private static void markGpuVisible(ParticleGpuSnapshot snap, QuadParticleRenderState state, int record) {
        int slot = snap.recordLayer[record];
        if (snap.layerVisibleCount[slot] == 0) {
            // Register the layer where vanilla's first add would, keeping layers() and its order.
            ((ParticleGpuRunHolder) state).ephemera$ensureLayer(snap.layers[slot]);
        }
        snap.markVisible(record);
    }

    private static void submitRun(ParticleGpuRunHolder holder, ParticleGpuFrame.Run run, ParticleGpuSnapshot snap, float tick) {
        run.forwardX = grpFwdX;
        run.forwardY = grpFwdY;
        run.forwardZ = grpFwdZ;
        run.farDepth = grpDepthFar;
        run.offsetX = (float) (snap.anchorX - grpCamX);
        run.offsetY = (float) (snap.anchorY - grpCamY);
        run.offsetZ = (float) (snap.anchorZ - grpCamZ);
        run.partialTick = tick;
        run.qx = grpCamQx; run.qy = grpCamQy; run.qz = grpCamQz; run.qw = grpCamQw;
        holder.ephemera$addGpuRun(run);
    }

    private static void flushGpuRuns(ParticleGpuSnapshot snap, QuadParticleRenderState state, float tick) {
        ParticleGpuRunHolder holder = (ParticleGpuRunHolder) state;
        int total = 0;
        for (int slot = 0; slot < snap.layerCount; slot++) {
            int count = snap.layerVisibleCount[slot];
            if (count == 0) {
                continue;
            }
            ParticleGpuFrame.Run run = ParticleGpuFrame.addRun(snap, snap.layers[slot], snap.layerVisible[slot], count);
            submitRun(holder, run, snap, tick);
            total += count;
        }
        if (total != 0) {
            ((QuadParticleStateDirectAccess) state).ephemera$addParticleCount(total);
        }
    }

    /**
     * One particle through the per-particle path, in queue position: the same tests, sheet cap and
     * emission as {@link #extractQuadGroupLoop}, without its batching.
     */
    private static void cpuParticle(
        SingleQuadParticle particle, ParticleOcclusionCacheAccess cache, short flags, QuadParticleRenderState state,
        ParticleRenderType particleType, Frustum frustum, Camera camera, float tick
    ) {
        if ((flags & FLAG_STANDARD) == 0) {
            extractNonStandard(particle, state, particleType, frustum, camera, tick);
            return;
        }
        try {
            ParticleAccessor p = (ParticleAccessor) particle;
            double xo = p.ephemera$xo(), yo = p.ephemera$yo(), zo = p.ephemera$zo();
            double px = p.ephemera$x(), py = p.ephemera$y(), pz = p.ephemera$z();
            double x = xo + (px - xo) * tick;
            double y = yo + (py - yo) * tick;
            double z = zo + (pz - zo) * tick;
            SingleQuadParticleAccessor sqp = (SingleQuadParticleAccessor) particle;
            boolean inlineExtract = grpInlineExtract;
            float quadSize = (inlineExtract && (flags & FLAG_VANILLA_QUAD_SIZE) != 0)
                ? sqp.ephemera$quadSize()
                : particle.getQuadSize(tick);
            double radius = Math.abs(quadSize) * 1.415 + 0.125;
            if (!Double.isFinite(x + y + z + radius)) {
                extractVirtual(particle, state, camera, tick, Float.NaN);
                return;
            }
            if (tooFar(p)) {
                return;
            }
            double depthForOcc = Double.NaN;
            if (grpDepthCheck) {
                double depth = (x - grpCamX) * grpFwdX + (y - grpCamY) * grpFwdY + (z - grpCamZ) * grpFwdZ;
                if (depth < -radius || depth > grpDepthFar + radius * 3.0 + 16.0) {
                    return;
                }
                depthForOcc = depth;
            }
            if (grpPlanesLoaded) {
                if (!intersectsPlanes(GROUP_FRUSTUM_PLANES, (float) (x - grpFCamX), (float) (y - grpFCamY), (float) (z - grpFCamZ), (float) radius)) {
                    return;
                }
            } else if (!intersectsFrustumSlow(frustum, x, y, z, radius)) {
                return;
            }
            if (grpOccReady && isParticleOccluded(particle, cache, x, y, z, radius, depthForOcc)) {
                return;
            }
            SingleQuadParticle.Layer layer = cache != null ? (SingleQuadParticle.Layer) cache.ephemera$constLayer() : null;
            if (layer == null) {
                layer = resolveLayer(sqp, cache, flags, inlineExtract);
            }
            if (frameMaxPerSheet > 0 && !SheetCaps.admit(SHEET_COUNTS, resolveSheetIndex(layer), frameMaxPerSheet)) {
                return;
            }
            if (inlineExtract && (flags & FLAG_INLINE_CLASS_CLEAN) != 0) {
                emitInline(particle, cache, state, camera, tick, flags, layer, quadSize, x, y, z, px, py, pz);
            } else {
                extractVirtual(particle, state, camera, tick, quadSize);
            }
        } catch (Throwable t) {
            throw particleCrash(t, particle, particleType);
        }
    }

    private static ReportedException particleCrash(Throwable t, SingleQuadParticle particle, ParticleRenderType particleType) {
        CrashReport report = CrashReport.forThrowable(t, "Rendering Particle");
        CrashReportCategory cat = report.addCategory("Particle being rendered");
        cat.setDetail("Particle", particle::toString);
        cat.setDetail("Particle Type", particleType::toString);
        return new ReportedException(report);
    }

    /**
     * Bit-identical to vanilla {@code Mth.floor} for every input the cell-key guard admits
     * (and everywhere in {@code [-2^31, 2^31)}): the truncation-then-adjust pattern matches
     * {@code (int) Math.floor(v)} exactly, including {@code -0.0}, NaN and values above
     * {@code Integer.MAX_VALUE} (both saturate to {@code Integer.MAX_VALUE}). They diverge only
     * below {@code -2^31}, where this wraps to {@code Integer.MAX_VALUE} while {@code Mth.floor}
     * saturates — unreachable because {@code packCellKey} callers guard {@code |x|, |z| < 30M}
     * and {@code |y| < 2048}.
     */
    static int fastFloor(double v) {
        int i = (int) v;
        return v < i ? i - 1 : i;
    }
}
