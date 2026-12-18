package com.ephemera.render.culling;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.culling.ParticleCellOcclusion;
import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.mixin.client.fastwrite.QuadParticleStorageAccess;
import com.ephemera.mixin.client.particle.CameraDepthAccessor;
import com.ephemera.mixin.client.particle.FrustumAccessor;
import com.ephemera.mixin.client.particle.ParticleAccessor;
import com.ephemera.mixin.client.particle.SingleQuadParticleAccessor;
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
    public static void beginFrame(Camera camera) {
        extracting = true;
        renderThread = Thread.currentThread();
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
    }
    public static void invalidateLight() {
        lightEpoch++;
        lastLightMruEpoch = 0L;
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
            extractQuadGroupLoop(particles, state, particleType, frustum, camera, tick);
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
        final int[] sheetCounts = SHEET_COUNTS;
        SingleQuadParticle.Layer lastLayer = lastSheetLayer;
        int lastIdx = lastSheetIdx;
        SingleQuadParticle.Layer emitLayer = null;
        QuadParticleStorageAccess emitStorage = null;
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
                            if (layer == emitLayer && emitStorage != null) {
                                storage = emitStorage;
                            } else {
                                Object raw = directState.ephemera$storageForLayer(layer);
                                if (raw instanceof QuadParticleStorageAccess s) {
                                    emitLayer = layer;
                                    emitStorage = s;
                                    storage = s;
                                } else {
                                    storage = null;
                                }
                            }
                            if (storage != null) {
                                emitInlineDirect(particle, cache, storage, camera, tick, flags, quadSize, x, y, z);
                                emitAdded++;
                                continue;
                            }
                        }
                        if (emitAdded != 0) {
                            directState.ephemera$addParticleCount(emitAdded);
                            emitAdded = 0;
                        }
                        emitInline(particle, cache, state, camera, tick, flags, layer, quadSize, x, y, z);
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

    /** Per-particle cached occlusion check with group cell MRU and direct pre-checked fallback. */
    private static boolean isParticleOccluded(
        SingleQuadParticle particle,
        ParticleOcclusionCacheAccess cache,
        double x, double y, double z, double radius, double depthForOcc
    ) {
        if (!(radius >= 0.0 && radius <= 0.5
                && Math.abs(x) < 30_000_064.0 && Math.abs(y) < 2048.0 && Math.abs(z) < 30_000_064.0)) {
            return false;
        }
        if (!grpOccSnapshotValid) {
            refreshOccSnapshot();
        }
        if (grpOccSnapshotValid) {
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
            int bx = fastFloor(x), by = fastFloor(y), bz = fastFloor(z);
            long cellKey = ParticleCellOcclusion.packCellKey(bx, by, bz);
            int lastRes = grpOccLastResult;
            if (lastRes >= 0 && grpOccLastKey == cellKey) {
                return lastRes != 0;
            }
            if (cache != null) {
                int hit = cache.ephemera$cachedOcc(grpOccEpoch, cellKey);
                if (hit >= 0) {
                    grpOccLastKey = cellKey;
                    grpOccLastResult = hit;
                    return hit != 0;
                }
            }
            int res = EntityOcclusionManager.particleOccludedCellPrechecked(cache, bx, by, bz, cellKey);
            if ((res & 2) != 0) {
                grpOccLastKey = cellKey;
                grpOccLastResult = res & 1;
            }
            return (res & 1) != 0;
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
        double x, double y, double z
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
                int base = lightDirectRenderThread(
                    cache, grpCachedLevel, lightEpoch, p.ephemera$x(), p.ephemera$y(), p.ephemera$z());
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
        double x, double y, double z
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
                int base = lightDirectRenderThread(
                    cache, grpCachedLevel, lightEpoch, p.ephemera$x(), p.ephemera$y(), p.ephemera$z());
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
        if (!frustum.pointInFrustum(p.ephemera$x(), p.ephemera$y(), p.ephemera$z())) {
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
