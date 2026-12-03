package com.ephemera.render.culling;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.culling.ParticleCellOcclusion;
import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.mixin.client.particle.CameraDepthAccessor;
import com.ephemera.mixin.client.particle.FrustumAccessor;
import com.ephemera.mixin.client.particle.ParticleAccessor;
import com.ephemera.mixin.client.particle.SingleQuadParticleAccessor;
import com.ephemera.render.terrain.FrustumFastCube;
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

import static org.joml.Math.fma;

/** Primitive coordinates throughout the hot path: no streams, boxed doubles, or temporary boxes. */
public final class ParticleCullingManager {
    private static final long[] LIGHT_KEYS = new long[4096], LIGHT_EPOCHS = new long[4096];
    private static final int[] LIGHT_VALUES = new int[4096];
    private static final int[] LIGHT_XS = new int[4096], LIGHT_YS = new int[4096], LIGHT_ZS = new int[4096];
    private static final SingleQuadParticle.Layer[] SHEETS = new SingleQuadParticle.Layer[64];
    private static final int[] SHEET_COUNTS = new int[64];
    private static final BlockPos.MutableBlockPos LIGHT_POS = new BlockPos.MutableBlockPos();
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
    // Per-QuadParticleGroup hoisted culling context (render-thread only, guarded by groupDepth == 1).
    private static int groupDepth;
    private static boolean groupFastActive;
    private static Frustum groupFrustum;
    private static FrustumFastCube groupFastFrustum;
    private static Camera groupCamera;
    private static double groupCamX, groupCamY, groupCamZ;
    private static float groupFwdX, groupFwdY, groupFwdZ;
    private static boolean groupDepthCheck;
    private static float groupDepthFar;
    private static boolean groupOcclusionReady;
    private static int groupMaxPerSheet;
    // Per-particle handoff from shouldExtract -> SingleQuadParticle.extract/extractRotatedQuad (render-thread only).
    private static SingleQuadParticle lastExtractedParticle;
    private static float lastExtractedTick;
    private static float lastExtractedQuadSize;
    // 2-entry MRU so alternating particle classes (e.g. Flame + Smoke) avoid ClassValue lookups.
    private static Class<?> lastQuadClass0, lastQuadClass1;
    private static byte lastQuadFlags0, lastQuadFlags1;
    /** Single-reference positive-only rotation reuse cache (atomic reference read, zero off-thread tearing). */
    private static Class<?> lastSafeRotClass;
    private static SingleQuadParticle.Layer lastSheetLayer;
    private static int lastSheetIdx;
    private static final byte FLAG_STANDARD = 1;
    private static final byte FLAG_VANILLA_LIGHT = 2;
    private static final byte FLAG_VANILLA_FACING = 4;
    private static final byte FLAG_INLINE_CLASS_CLEAN = 8;
    private static final byte FLAG_VANILLA_UV = 16;
    private static final byte FLAG_VANILLA_QUAD_SIZE = 32;
    private static final byte FLAG_CONST_LAYER = 64;
    // Bytecode-verified vanilla SingleQuadParticle subclasses whose getLayer() returns a constant
    // SingleQuadParticle.Layer static field (union of MC 26.2 and MC 26.3). Excludes instance-dependent
    // layers (BlockMarker, BreakingItemParticle, TerrainParticle, FlyTowardsPositionParticle).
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
    private static final ClassValue<Byte> QUAD_FLAGS = new ClassValue<>() {
        @Override protected Byte computeValue(Class<?> type) {
            if (!type.getName().startsWith("net.minecraft.client.particle.")) return (byte) 0;
            try {
                boolean std = true;
                boolean vanillaLight = true;
                boolean vanillaUv = true;
                boolean cleanHierarchy = true;
                Class<?> layerDeclarer = null;
                for (Class<?> c = type; c != null && c != SingleQuadParticle.class; c = c.getSuperclass()) {
                    if (cleanHierarchy && ClientMixinIntrospection.hasForeignMixins(c)) {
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
                if (!std) return (byte) 0;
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
                return (byte) flags;
            } catch (ReflectiveOperationException e) { return (byte) 0; }
        }
    };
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
            && !ClientMixinIntrospection.hasForeignMixins(SingleQuadParticle.class)
            && !ClientMixinIntrospection.hasForeignMixins(Particle.class)
            && !ClientMixinIntrospection.hasForeignMixins(QuadParticleRenderState.class);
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
        boolean ok = !ClientMixinIntrospection.hasForeignMixins(Particle.class);
        particleClassCleanGate = ok ? 1 : 0;
        return ok;
    }
    private static boolean isFrustumSnapshotAllowed() {
        int g = frustumSnapshotGate;
        if (g >= 0) return g == 1;
        boolean ok = !ClientMixinIntrospection.hasForeignMixins(Frustum.class);
        frustumSnapshotGate = ok ? 1 : 0;
        return ok;
    }
    private ParticleCullingManager() { }
    public static void beginFrame() { beginFrame(null); }
    public static void beginFrame(Camera camera) {
        extracting = true;
        renderThread = Thread.currentThread();
        groupDepth = 0;
        groupFastActive = false;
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
    public static boolean beginGroup(Frustum frustum, Camera camera) {
        if (Thread.currentThread() != renderThread) {
            return false;
        }
        if (groupDepth != 0) {
            groupDepth++;
            groupFastActive = false;
            lastExtractedParticle = null;
            return true;
        }
        lastExtractedParticle = null;
        if (!extracting || !frameCulling || camera == null) {
            groupDepth = 1;
            groupFastActive = false;
            return true;
        }
        double camX, camY, camZ;
        float fwdX, fwdY, fwdZ;
        boolean depthCheck;
        float depthFar;
        boolean occlusionReady;
        FrustumFastCube fastFrustum;
        if (camera == frameCamera) {
            camX = frameCamX; camY = frameCamY; camZ = frameCamZ;
            fwdX = frameFwdX; fwdY = frameFwdY; fwdZ = frameFwdZ;
            depthCheck = frameDepthCheck;
            depthFar = frameDepthFar;
            occlusionReady = frameOcclusionReady;
            fastFrustum = (frustum == frameFrustum)
                ? frameFastFrustum
                : (frustum instanceof FrustumFastCube fc ? fc : null);
        } else {
            // Read all camera state into locals before mutating groupDepth/groupFastActive so throws never leak scope.
            var pos = camera.position();
            camX = pos.x; camY = pos.y; camZ = pos.z;
            var fwd = camera.forwardVector();
            fwdX = fwd.x(); fwdY = fwd.y(); fwdZ = fwd.z();
            depthCheck = camera.getCapturedFrustum() == null && !camera.isPanoramicMode();
            depthFar = depthCheck ? ((CameraDepthAccessor) camera).ephemera$depthFar() : 0f;
            occlusionReady = frameOcclusion && EntityOcclusionManager.isReadyForParticles(camera);
            fastFrustum = frustum instanceof FrustumFastCube fc ? fc : null;
        }
        groupFrustum = frustum;
        groupFastFrustum = fastFrustum;
        groupCamera = camera;
        groupCamX = camX; groupCamY = camY; groupCamZ = camZ;
        groupFwdX = fwdX; groupFwdY = fwdY; groupFwdZ = fwdZ;
        groupDepthCheck = depthCheck;
        groupDepthFar = depthFar;
        groupOcclusionReady = occlusionReady;
        groupMaxPerSheet = frameMaxPerSheet;
        groupDepth = 1;
        groupFastActive = true;
        return true;
    }
    public static void endGroup() {
        if (Thread.currentThread() != renderThread) {
            return;
        }
        lastExtractedParticle = null;
        if (groupDepth > 0 && --groupDepth == 0) {
            groupFastActive = false;
            groupFrustum = null;
            groupFastFrustum = null;
            groupCamera = null;
        }
    }
    public static void endFrame() {
        extracting = false;
        groupDepth = 0;
        groupFastActive = false;
        groupFrustum = null;
        groupFastFrustum = null;
        groupCamera = null;
        lastExtractedParticle = null;
        frameCamera = null;
        frameLevel = null;
        frameFrustum = null;
        frameFastFrustum = null;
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
    public static void invalidateLight() {
        lightEpoch++;
        lastLightMruEpoch = 0L;
    }
    public static boolean isCullingEnabled() {
        return extracting ? frameCulling : EphemeraCommon.config().particleCulling;
    }
    /**
     * Defer vanilla's {@code Frustum.pointInFrustum} only for standard quad particles that will be
     * envelope-culled by {@link #shouldExtract}; custom/non-standard particles always keep vanilla's
     * own frustum check across every path (active group, nested, fallback, and off-thread).
     */
    public static boolean shouldDeferPointTest(SingleQuadParticle particle) {
        if (Thread.currentThread() == renderThread) {
            if (extracting ? !frameCulling : !EphemeraCommon.config().particleCulling) {
                return false;
            }
            return isStandardQuadRenderThread(particle.getClass());
        }
        return EphemeraCommon.config().particleCulling && (QUAD_FLAGS.get(particle.getClass()) & FLAG_STANDARD) != 0;
    }
    /** Render-thread-only 2-entry MRU; off-thread callers query {@link #QUAD_FLAGS} directly. */
    private static boolean isStandardQuadRenderThread(Class<?> cls) {
        if (cls == lastQuadClass0) return (lastQuadFlags0 & FLAG_STANDARD) != 0;
        if (cls == lastQuadClass1) return (lastQuadFlags1 & FLAG_STANDARD) != 0;
        byte flags = QUAD_FLAGS.get(cls);
        lastQuadClass1 = lastQuadClass0;
        lastQuadFlags1 = lastQuadFlags0;
        lastQuadClass0 = cls;
        lastQuadFlags0 = flags;
        return (flags & FLAG_STANDARD) != 0;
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
            // Standard quad already validated on render thread in shouldExtract (no extractRotatedQuad override).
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
     * One-shot handoff returning the quad size already computed during {@link #shouldExtract}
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
    public static boolean shouldExtract(SingleQuadParticle particle, Frustum frustum, Camera camera, float tick) {
        boolean onRenderThread = Thread.currentThread() == renderThread;
        if (onRenderThread) {
            lastExtractedParticle = null;
        }
        if (groupFastActive && frustum == groupFrustum && camera == groupCamera && onRenderThread) {
            if (!isStandardQuadRenderThread(particle.getClass())) {
                // Non-standard particles already ran vanilla's Frustum.pointInFrustum in deferPointTest.
                lastExtractedParticle = null;
                return true;
            }
            ParticleAccessor p = (ParticleAccessor) particle;
            double xo = p.ephemera$xo();
            double yo = p.ephemera$yo();
            double zo = p.ephemera$zo();
            double x = xo + (p.ephemera$x() - xo) * tick;
            double y = yo + (p.ephemera$y() - yo) * tick;
            double z = zo + (p.ephemera$z() - zo) * tick;
            float quadSize = particle.getQuadSize(tick);
            double radius = Math.abs(quadSize) * 1.415 + .125;
            if (!Double.isFinite(x + y + z + radius)) {
                lastExtractedParticle = null;
                return true;
            }
            if (groupDepthCheck) {
                double depth = (x - groupCamX) * groupFwdX + (y - groupCamY) * groupFwdY + (z - groupCamZ) * groupFwdZ;
                if (depth < -radius || depth > groupDepthFar + radius * 3 + 16) return false;
            }
            FrustumFastCube fastCube = groupFastFrustum;
            if (fastCube != null) {
                if (!fastCube.ephemera$intersectsCube(x, y, z, radius)) return false;
            } else if (!frustum.pointInFrustum(x, y, z)) {
                int result = ((FrustumAccessor) frustum).ephemera$cube(x - radius, y - radius, z - radius, x + radius, y + radius, z + radius);
                if (result != -1 && result != -2) return false;
            }
            if (groupOcclusionReady && EntityOcclusionManager.particleOccludedFast(x, y, z, radius)) return false;
            if (!admit(((SingleQuadParticleAccessor) particle).ephemera$layer(), groupMaxPerSheet)) return false;
            lastExtractedParticle = particle;
            lastExtractedTick = tick;
            lastExtractedQuadSize = quadSize;
            return true;
        }
        boolean fastFrame = extracting && camera == frameCamera && onRenderThread;
        if (fastFrame) {
            if (!frameCulling || !isStandardQuadRenderThread(particle.getClass())) return true;
        } else {
            if (!EphemeraCommon.config().particleCulling) return true;
            boolean std = onRenderThread
                ? isStandardQuadRenderThread(particle.getClass())
                : (QUAD_FLAGS.get(particle.getClass()) & FLAG_STANDARD) != 0;
            if (!std) return true;
        }
        ParticleAccessor p = (ParticleAccessor) particle;
        double x = p.ephemera$xo() + (p.ephemera$x() - p.ephemera$xo()) * tick;
        double y = p.ephemera$yo() + (p.ephemera$y() - p.ephemera$yo()) * tick;
        double z = p.ephemera$zo() + (p.ephemera$z() - p.ephemera$zo()) * tick;
        float quadSize = particle.getQuadSize(tick);
        double radius = Math.abs(quadSize) * 1.415 + .125;
        if (!Double.isFinite(x + y + z + radius)) return true;
        // A depth-distance rejection uses the actual camera near/far planes, never an arbitrary range.
        if (fastFrame) {
            if (frameDepthCheck) {
                double depth = (x - frameCamX) * frameFwdX + (y - frameCamY) * frameFwdY + (z - frameCamZ) * frameFwdZ;
                if (depth < -radius || depth > frameDepthFar + radius * 3 + 16) return false;
            }
        } else if (camera.getCapturedFrustum() == null && !camera.isPanoramicMode()) {
            var pos = camera.position();
            var fwd = camera.forwardVector();
            double depth = (x - pos.x) * fwd.x() + (y - pos.y) * fwd.y() + (z - pos.z) * fwd.z();
            if (depth < -radius || depth > ((CameraDepthAccessor) camera).ephemera$depthFar() + radius * 3 + 16) return false;
        }
        // 1-pass branchless 6-plane cube intersection via FrustumFastCube (zero point+AABB double work).
        FrustumFastCube fastCube = (fastFrame && frustum == frameFrustum)
            ? frameFastFrustum
            : (frustum instanceof FrustumFastCube fc ? fc : null);
        if (fastCube != null) {
            if (!fastCube.ephemera$intersectsCube(x, y, z, radius)) return false;
        } else if (!frustum.pointInFrustum(x, y, z)) {
            int result = ((FrustumAccessor) frustum).ephemera$cube(x - radius, y - radius, z - radius, x + radius, y + radius, z + radius);
            if (result != -1 && result != -2) return false;
        }
        if (fastFrame) {
            if (frameOcclusionReady && EntityOcclusionManager.particleOccludedFast(x, y, z, radius)) return false;
            if (!admit(((SingleQuadParticleAccessor) particle).ephemera$layer(), frameMaxPerSheet)) return false;
            lastExtractedParticle = particle;
            lastExtractedTick = tick;
            lastExtractedQuadSize = quadSize;
            return true;
        }
        if (EphemeraCommon.config().particleOcclusionCulling
                && EntityOcclusionManager.particleOccluded(x, y, z, radius)) return false;
        return admit(((SingleQuadParticleAccessor) particle).ephemera$layer(), EphemeraCommon.config().maxParticlesPerSheet);
    }
    private static boolean admit(SingleQuadParticle.Layer layer, int limit) {
        if (limit <= 0) return true;
        if (layer == lastSheetLayer && lastSheetIdx >= 0) {
            return SHEET_COUNTS[lastSheetIdx]++ < limit;
        }
        for (int i = 0; i < SHEETS.length; i++) {
            if (SHEETS[i] == null) SHEETS[i] = layer;
            if (SHEETS[i] == layer) {
                lastSheetLayer = layer;
                lastSheetIdx = i;
                return SHEET_COUNTS[i]++ < limit;
            }
        }
        return true; // Unknown sheets beyond the fixed table retain vanilla behavior.
    }
    public static int light(ClientLevel level, double x, double y, double z) {
        if (extracting && level != null && level == frameLevel && Thread.currentThread() == renderThread) {
            if (!frameLightmapCache) {
                BlockPos pos = BlockPos.containing(x, y, z);
                return level.hasChunkAt(pos) ? LightCoordsUtil.getLightCoords(level, pos) : 15728640;
            }
            int bx = fastFloor(x), by = fastFloor(y), bz = fastFloor(z);
            long epoch = lightEpoch;
            if (lastLightMruEpoch == epoch && lastLightMruBx == bx && lastLightMruBy == by && lastLightMruBz == bz) {
                return lastLightMruValue;
            }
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
                BlockPos pos = new BlockPos(bx, by, bz);
                loaded = level.hasChunkAt(pos);
                value = loaded ? LightCoordsUtil.getLightCoords(level, pos) : 15728640;
                if (lightEpoch == epoch) {
                    LIGHT_KEYS[s] = key;
                    LIGHT_EPOCHS[s] = (epoch << 1) | (loaded ? 1L : 0L);
                    LIGHT_VALUES[s] = value;
                    LIGHT_XS[s] = bx; LIGHT_YS[s] = by; LIGHT_ZS[s] = bz;
                }
            }
            if (lightEpoch == epoch) {
                lastLightMruEpoch = epoch;
                lastLightMruLoaded = loaded;
                lastLightMruBx = bx;
                lastLightMruBy = by;
                lastLightMruBz = bz;
                lastLightMruValue = value;
            }
            return value;
        }
        if (!EphemeraCommon.config().particleLightmapCache || !Minecraft.getInstance().isSameThread()) {
            BlockPos pos = BlockPos.containing(x, y, z);
            return level.hasChunkAt(pos) ? LightCoordsUtil.getLightCoords(level, pos) : 15728640;
        }
        BlockPos pos = BlockPos.containing(x, y, z);
        return level.hasChunkAt(pos) ? LightCoordsUtil.getLightCoords(level, pos) : 15728640;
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
            long epoch = lightEpoch;
            long st = cache.ephemera$lightState();
            if ((st >>> 1) == epoch && cache.ephemera$lightX() == x
                    && cache.ephemera$lightY() == y && cache.ephemera$lightZ() == z) {
                LIGHT_POS.set(fastFloor(x), fastFloor(y), fastFloor(z));
                return LIGHT_POS;
            }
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
            double px = 0.0, py = 0.0, pz = 0.0;
            boolean posMatchesParticle = false;
            if (cache != null) {
                ParticleAccessor pa = (ParticleAccessor) particle;
                px = pa.ephemera$x(); py = pa.ephemera$y(); pz = pa.ephemera$z();
                long st = cache.ephemera$lightState();
                if ((st >>> 1) == epoch && cache.ephemera$lightX() == px
                        && cache.ephemera$lightY() == py && cache.ephemera$lightZ() == pz
                        && fastFloor(px) == bx && fastFloor(py) == by && fastFloor(pz) == bz) {
                    return (st & 1L) != 0L;
                }
                posMatchesParticle = fastFloor(px) == bx && fastFloor(py) == by && fastFloor(pz) == bz;
            }
            if (lastLightMruEpoch == epoch && lastLightMruBx == bx && lastLightMruBy == by && lastLightMruBz == bz) {
                if (cache != null && posMatchesParticle) {
                    cache.ephemera$setLightCache((epoch << 1) | (lastLightMruLoaded ? 1L : 0L), px, py, pz, lastLightMruValue);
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
                if (cache != null && posMatchesParticle) {
                    cache.ephemera$setLightCache(est, px, py, pz, val);
                }
                return loaded;
            }
            if (!level.hasChunkAt(pos)) {
                if (lightEpoch == epoch) {
                    long unloadedState = epoch << 1;
                    LIGHT_KEYS[s] = key; LIGHT_EPOCHS[s] = unloadedState; LIGHT_VALUES[s] = 15728640;
                    LIGHT_XS[s] = bx; LIGHT_YS[s] = by; LIGHT_ZS[s] = bz;
                    lastLightMruEpoch = epoch;
                    lastLightMruLoaded = false;
                    lastLightMruBx = bx;
                    lastLightMruBy = by;
                    lastLightMruBz = bz;
                    lastLightMruValue = 15728640;
                    if (cache != null && posMatchesParticle) {
                        cache.ephemera$setLightCache(unloadedState, px, py, pz, 15728640);
                    }
                }
                return false;
            }
            return true;
        }
        return level.hasChunkAt(pos);
    }

    /** Redirect target for {@code LightCoordsUtil.getLightCoords} inside {@code Particle.getLightCoords}. */
    public static int getCachedLightCoords(Particle particle, BlockAndLightGetter level, BlockPos pos) {
        if (extracting && level != null && level == frameLevel && frameLightmapCache
                && Thread.currentThread() == renderThread) {
            long epoch = lightEpoch;
            int bx = pos.getX(), by = pos.getY(), bz = pos.getZ();
            ParticleOcclusionCacheAccess cache = particle instanceof ParticleOcclusionCacheAccess c ? c : null;
            double px = 0.0, py = 0.0, pz = 0.0;
            boolean posMatchesParticle = false;
            if (cache != null) {
                ParticleAccessor pa = (ParticleAccessor) particle;
                px = pa.ephemera$x(); py = pa.ephemera$y(); pz = pa.ephemera$z();
                long st = cache.ephemera$lightState();
                if ((st >>> 1) == epoch && (st & 1L) != 0L && cache.ephemera$lightX() == px
                        && cache.ephemera$lightY() == py && cache.ephemera$lightZ() == pz
                        && fastFloor(px) == bx && fastFloor(py) == by && fastFloor(pz) == bz) {
                    return cache.ephemera$lightValue();
                }
                posMatchesParticle = fastFloor(px) == bx && fastFloor(py) == by && fastFloor(pz) == bz;
            }
            if (lastLightMruEpoch == epoch && lastLightMruLoaded
                    && lastLightMruBx == bx && lastLightMruBy == by && lastLightMruBz == bz) {
                if (cache != null && posMatchesParticle) {
                    cache.ephemera$setLightCache((epoch << 1) | 1L, px, py, pz, lastLightMruValue);
                }
                return lastLightMruValue;
            }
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
                if (cache != null && posMatchesParticle) {
                    cache.ephemera$setLightCache(loadedState, px, py, pz, value);
                }
            }
            return value;
        }
        return LightCoordsUtil.getLightCoords(level, pos);
    }

    /**
     * Direct render-thread lightmap lookup at uninterpolated particle coordinates {@code (px, py, pz)}
     * matching {@code Particle.getLightCoords(float)} exactly: per-particle O(1) hit first, then
     * 1-entry MRU, 4096-entry cache, and invocation-owned immutable {@code BlockPos} on cold miss.
     */
    private static int lightDirectRenderThread(Particle particle, ClientLevel level, double px, double py, double pz) {
        long epoch = lightEpoch;
        ParticleOcclusionCacheAccess cache = particle instanceof ParticleOcclusionCacheAccess c ? c : null;
        if (cache != null) {
            long st = cache.ephemera$lightState();
            if ((st >>> 1) == epoch && cache.ephemera$lightX() == px
                    && cache.ephemera$lightY() == py && cache.ephemera$lightZ() == pz) {
                return cache.ephemera$lightValue();
            }
        }
        int bx = fastFloor(px), by = fastFloor(py), bz = fastFloor(pz);
        if (lastLightMruEpoch == epoch && lastLightMruBx == bx && lastLightMruBy == by && lastLightMruBz == bz) {
            int val = lastLightMruValue;
            if (cache != null) {
                cache.ephemera$setLightCache((epoch << 1) | (lastLightMruLoaded ? 1L : 0L), px, py, pz, val);
            }
            return val;
        }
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
            BlockPos pos = new BlockPos(bx, by, bz);
            loaded = level.hasChunkAt(pos);
            value = loaded ? LightCoordsUtil.getLightCoords(level, pos) : 15728640;
            if (lightEpoch == epoch) {
                LIGHT_KEYS[s] = key;
                LIGHT_EPOCHS[s] = (epoch << 1) | (loaded ? 1L : 0L);
                LIGHT_VALUES[s] = value;
                LIGHT_XS[s] = bx; LIGHT_YS[s] = by; LIGHT_ZS[s] = bz;
            }
        }
        if (lightEpoch == epoch) {
            long state = (epoch << 1) | (loaded ? 1L : 0L);
            lastLightMruEpoch = epoch;
            lastLightMruLoaded = loaded;
            lastLightMruBx = bx;
            lastLightMruBy = by;
            lastLightMruBz = bz;
            lastLightMruValue = value;
            if (cache != null) {
                cache.ephemera$setLightCache(state, px, py, pz, value);
            }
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
        boolean sameCamera = camera == frameCamera;
        double camX = sameCamera ? frameCamX : 0.0;
        double camY = sameCamera ? frameCamY : 0.0;
        double camZ = sameCamera ? frameCamZ : 0.0;
        float camQx = 0.0f, camQy = 0.0f, camQz = 0.0f, camQw = 1.0f;
        float fwdX = sameCamera ? frameFwdX : 0.0f;
        float fwdY = sameCamera ? frameFwdY : 0.0f;
        float fwdZ = sameCamera ? frameFwdZ : 0.0f;
        boolean depthCheck = sameCamera && frameDepthCheck;
        float depthFar = sameCamera ? frameDepthFar : 0.0f;
        boolean occlusionReady = sameCamera && frameOcclusionReady;
        FrustumFastCube fastCube = (sameCamera && frustum == frameFrustum)
            ? frameFastFrustum
            : (frustum instanceof FrustumFastCube fc ? fc : null);
        boolean canSnapshotPlanes = fastCube != null && frustum != null
            && frustum.getClass() == Frustum.class && isFrustumSnapshotAllowed();
        // Lazy camera + frustum + occlusion snapshot inside the first standard particle's try/catch
        // so any throwing hook stays inside vanilla's ReportedException boundary and any live camera
        // move or !sameCamera prepareFrame updates occEpoch/occCamX/occCamZ before first use.
        boolean camResolved = false;
        boolean rotResolved = false;
        boolean planesLoaded = false;
        double fCamX = 0.0, fCamY = 0.0, fCamZ = 0.0;
        float nzX = 0f, nzY = 0f, nzZ = 0f, nzW = 0f, nzAbs = 0f;
        float nxX = 0f, nxY = 0f, nxZ = 0f, nxW = 0f, nxAbs = 0f;
        float pxX = 0f, pxY = 0f, pxZ = 0f, pxW = 0f, pxAbs = 0f;
        float nyX = 0f, nyY = 0f, nyZ = 0f, nyW = 0f, nyAbs = 0f;
        float pyX = 0f, pyY = 0f, pyZ = 0f, pyW = 0f, pyAbs = 0f;
        float pzX = 0f, pzY = 0f, pzZ = 0f, pzW = 0f, pzAbs = 0f;
        long occEpoch = Long.MIN_VALUE;
        long occTerrainStamp = Long.MIN_VALUE;
        double occCamX = 0.0, occCamY = 0.0, occCamZ = 0.0;
        double occAnchorX = 0.0, occAnchorY = 0.0, occAnchorZ = 0.0;
        boolean occSnapshotValid = false;
        int maxPerSheet = frameMaxPerSheet;
        boolean inlineExtract = isInlineExtractAllowed();
        boolean directLight = inlineExtract && frameLightmapCache && frameLevel != null && isDirectLightAllowed();
        ClientLevel cachedLevel = frameLevel;
        // 2-entry local class MRU in registers: handles alternating particle pairs (e.g. Flame + Smoke)
        // with zero static writes or Thread.currentThread() calls. Active class is always in slot 0 so
        // constant-layer hits read layer0 directly without a megamorphic getLayer() virtual dispatch.
        Class<?> cls0 = lastQuadClass0, cls1 = lastQuadClass1;
        byte flags0 = lastQuadFlags0, flags1 = lastQuadFlags1;
        SingleQuadParticle.Layer layer0 = null, layer1 = null;
        groupDepth = 1;
        groupFastActive = true;
        lastExtractedParticle = null;
        try {
            for (SingleQuadParticle particle : particles) {
                Class<?> cls = particle.getClass();
                byte flags;
                if (cls == cls0) {
                    flags = flags0;
                } else if (cls == cls1) {
                    Class<?> tmpC = cls0; cls0 = cls1; cls1 = tmpC;
                    byte tmpF = flags0; flags0 = flags1; flags1 = tmpF;
                    SingleQuadParticle.Layer tmpL = layer0; layer0 = layer1; layer1 = tmpL;
                    flags = flags0;
                } else {
                    flags = QUAD_FLAGS.get(cls);
                    cls1 = cls0; flags1 = flags0; layer1 = layer0;
                    cls0 = cls; flags0 = flags; layer0 = null;
                }
                ParticleAccessor p = (ParticleAccessor) particle;
                if ((flags & FLAG_STANDARD) == 0) {
                    lastExtractedParticle = null;
                    if (!frustum.pointInFrustum(p.ephemera$x(), p.ephemera$y(), p.ephemera$z())) {
                        continue;
                    }
                    try {
                        particle.extract(state, camera, tick);
                        occSnapshotValid = false;
                    } catch (Throwable t) {
                        CrashReport report = CrashReport.forThrowable(t, "Rendering Particle");
                        CrashReportCategory cat = report.addCategory("Particle being rendered");
                        cat.setDetail("Particle", particle::toString);
                        cat.setDetail("Particle Type", particleType::toString);
                        throw new ReportedException(report);
                    }
                    occSnapshotValid = false;
                    lastExtractedParticle = null;
                } else {
                    try {
                        if (!camResolved) {
                            var camPos = camera.position();
                            if (!sameCamera) {
                                camX = camPos.x; camY = camPos.y; camZ = camPos.z;
                                var fwd = camera.forwardVector();
                                fwdX = fwd.x(); fwdY = fwd.y(); fwdZ = fwd.z();
                                depthCheck = camera.getCapturedFrustum() == null && !camera.isPanoramicMode();
                                depthFar = depthCheck ? ((CameraDepthAccessor) camera).ephemera$depthFar() : 0f;
                                occlusionReady = frameOcclusion && EntityOcclusionManager.isReadyForParticles(camera);
                            } else if (camPos.x != camX || camPos.y != camY || camPos.z != camZ) {
                                camX = camPos.x; camY = camPos.y; camZ = camPos.z;
                                var fwd = camera.forwardVector();
                                fwdX = fwd.x(); fwdY = fwd.y(); fwdZ = fwd.z();
                                occlusionReady = frameOcclusion && EntityOcclusionManager.isReadyForParticles(camera);
                            }
                            if (occlusionReady) {
                                occEpoch = EntityOcclusionManager.particleOccEpoch();
                                occTerrainStamp = EntityOcclusionManager.terrainStamp();
                                occCamX = EntityOcclusionManager.particleOccCamX();
                                occCamY = EntityOcclusionManager.particleOccCamY();
                                occCamZ = EntityOcclusionManager.particleOccCamZ();
                                occAnchorX = EntityOcclusionManager.particleOccAnchorX();
                                occAnchorY = EntityOcclusionManager.particleOccAnchorY();
                                occAnchorZ = EntityOcclusionManager.particleOccAnchorZ();
                                occSnapshotValid = EntityOcclusionManager.isParticleOccSnapshotValid(occEpoch, occCamX, occCamZ);
                            }
                            if (canSnapshotPlanes) {
                                fastCube.ephemera$copyPlanes(GROUP_FRUSTUM_CAM, GROUP_FRUSTUM_PLANES);
                                fCamX = GROUP_FRUSTUM_CAM[0]; fCamY = GROUP_FRUSTUM_CAM[1]; fCamZ = GROUP_FRUSTUM_CAM[2];
                                nzX = GROUP_FRUSTUM_PLANES[0];  nzY = GROUP_FRUSTUM_PLANES[1];  nzZ = GROUP_FRUSTUM_PLANES[2];  nzW = GROUP_FRUSTUM_PLANES[3];  nzAbs = GROUP_FRUSTUM_PLANES[4];
                                nxX = GROUP_FRUSTUM_PLANES[5];  nxY = GROUP_FRUSTUM_PLANES[6];  nxZ = GROUP_FRUSTUM_PLANES[7];  nxW = GROUP_FRUSTUM_PLANES[8];  nxAbs = GROUP_FRUSTUM_PLANES[9];
                                pxX = GROUP_FRUSTUM_PLANES[10]; pxY = GROUP_FRUSTUM_PLANES[11]; pxZ = GROUP_FRUSTUM_PLANES[12]; pxW = GROUP_FRUSTUM_PLANES[13]; pxAbs = GROUP_FRUSTUM_PLANES[14];
                                nyX = GROUP_FRUSTUM_PLANES[15]; nyY = GROUP_FRUSTUM_PLANES[16]; nyZ = GROUP_FRUSTUM_PLANES[17]; nyW = GROUP_FRUSTUM_PLANES[18]; nyAbs = GROUP_FRUSTUM_PLANES[19];
                                pyX = GROUP_FRUSTUM_PLANES[20]; pyY = GROUP_FRUSTUM_PLANES[21]; pyZ = GROUP_FRUSTUM_PLANES[22]; pyW = GROUP_FRUSTUM_PLANES[23]; pyAbs = GROUP_FRUSTUM_PLANES[24];
                                pzX = GROUP_FRUSTUM_PLANES[25]; pzY = GROUP_FRUSTUM_PLANES[26]; pzZ = GROUP_FRUSTUM_PLANES[27]; pzW = GROUP_FRUSTUM_PLANES[28]; pzAbs = GROUP_FRUSTUM_PLANES[29];
                                planesLoaded = true;
                            }
                            camResolved = true;
                        }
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
                        if (Double.isFinite(x + y + z + radius)) {
                            double depthForOcc = Double.NaN;
                            if (depthCheck) {
                                double depth = (x - camX) * fwdX + (y - camY) * fwdY + (z - camZ) * fwdZ;
                                if (depth < -radius || depth > depthFar + radius * 3.0 + 16.0) {
                                    continue;
                                }
                                depthForOcc = depth;
                            }
                            if (planesLoaded) {
                                float fx = (float) (x - fCamX);
                                float fy = (float) (y - fCamY);
                                float fz = (float) (z - fCamZ);
                                float fr = (float) radius;
                                if (!(fma(nzX, fx, fma(nzY, fy, fma(nzZ, fz, fma(nzAbs, fr, nzW)))) >= 0f
                                        && fma(nxX, fx, fma(nxY, fy, fma(nxZ, fz, fma(nxAbs, fr, nxW)))) >= 0f
                                        && fma(pxX, fx, fma(pxY, fy, fma(pxZ, fz, fma(pxAbs, fr, pxW)))) >= 0f
                                        && fma(nyX, fx, fma(nyY, fy, fma(nyZ, fz, fma(nyAbs, fr, nyW)))) >= 0f
                                        && fma(pyX, fx, fma(pyY, fy, fma(pyZ, fz, fma(pyAbs, fr, pyW)))) >= 0f
                                        && fma(pzX, fx, fma(pzY, fy, fma(pzZ, fz, fma(pzAbs, fr, pzW)))) >= 0f)) {
                                    continue;
                                }
                            } else if (fastCube != null) {
                                if (!fastCube.ephemera$intersectsCube(x, y, z, radius)) {
                                    continue;
                                }
                            } else if (!frustum.pointInFrustum(x, y, z)) {
                                int res = ((FrustumAccessor) frustum).ephemera$cube(
                                    x - radius, y - radius, z - radius, x + radius, y + radius, z + radius);
                                if (res != -1 && res != -2) {
                                    continue;
                                }
                            }
                            if (occlusionReady && radius >= 0.0 && radius <= 0.5
                                    && Math.abs(x) < 30_000_064.0 && Math.abs(y) < 2048.0 && Math.abs(z) < 30_000_064.0) {
                                if (!occSnapshotValid) {
                                    occEpoch = EntityOcclusionManager.particleOccEpoch();
                                    occTerrainStamp = EntityOcclusionManager.terrainStamp();
                                    occCamX = EntityOcclusionManager.particleOccCamX();
                                    occCamY = EntityOcclusionManager.particleOccCamY();
                                    occCamZ = EntityOcclusionManager.particleOccCamZ();
                                    occAnchorX = EntityOcclusionManager.particleOccAnchorX();
                                    occAnchorY = EntityOcclusionManager.particleOccAnchorY();
                                    occAnchorZ = EntityOcclusionManager.particleOccAnchorZ();
                                    occSnapshotValid = EntityOcclusionManager.isParticleOccSnapshotValid(occEpoch, occCamX, occCamZ);
                                }
                                if (occSnapshotValid && EntityOcclusionManager.terrainStamp() == occTerrainStamp) {
                                    double odx = x - occCamX, odz = z - occCamZ;
                                    if (odx * odx + odz * odz <= EntityOcclusionManager.PARTICLE_OCCLUSION_MAX_HORIZ_SQ) {
                                        boolean farEnough;
                                        if (depthForOcc >= ParticleCellOcclusion.SAFE_DEPTH_SKIP_THRESHOLD) {
                                            farEnough = true;
                                        } else {
                                            double ody = y - occCamY;
                                            if (odx * odx + ody * ody + odz * odz < 9.0) {
                                                farEnough = false;
                                            } else {
                                                double adx = x - occAnchorX, ady = y - occAnchorY, adz = z - occAnchorZ;
                                                farEnough = adx * adx + ady * ady + adz * adz >= ParticleCellOcclusion.NEAR_ANCHOR_DIST_SQ;
                                            }
                                        }
                                        if (farEnough) {
                                            if (particle instanceof ParticleOcclusionCacheAccess occCache) {
                                                long cellKey = ParticleCellOcclusion.packCellKey(fastFloor(x), fastFloor(y), fastFloor(z));
                                                long st = occCache.ephemera$occState();
                                                if ((st >>> 1) == occEpoch && occCache.ephemera$occKey() == cellKey) {
                                                    if ((st & 1L) != 0L) {
                                                        continue;
                                                    }
                                                } else if (EntityOcclusionManager.particleOccludedFast(particle, x, y, z, radius, depthForOcc)) {
                                                    continue;
                                                }
                                            } else if (EntityOcclusionManager.particleOccludedFast(particle, x, y, z, radius, depthForOcc)) {
                                                continue;
                                            }
                                        }
                                    }
                                } else if (EntityOcclusionManager.particleOccludedFast(particle, x, y, z, radius, depthForOcc)) {
                                    continue;
                                }
                            }
                            SingleQuadParticle.Layer layer;
                            if (inlineExtract && (flags & FLAG_CONST_LAYER) != 0) {
                                layer = layer0;
                                if (layer == null) {
                                    layer = sqp.ephemera$layer();
                                    layer0 = layer;
                                }
                            } else {
                                layer = sqp.ephemera$layer();
                            }
                            if (!admit(layer, maxPerSheet)) {
                                continue;
                            }
                            if (inlineExtract && (flags & FLAG_INLINE_CLASS_CLEAN) != 0) {
                                lastExtractedParticle = null;
                                if (!rotResolved) {
                                    Quaternionfc camRot = camera.rotation();
                                    camQx = camRot.x(); camQy = camRot.y(); camQz = camRot.z(); camQw = camRot.w();
                                    rotResolved = true;
                                }
                                float qx, qy, qz, qw;
                                float roll = sqp.ephemera$roll();
                                if ((flags & FLAG_VANILLA_FACING) != 0 && roll == 0.0f) {
                                    qx = camQx; qy = camQy; qz = camQz; qw = camQw;
                                } else {
                                    Quaternionf rot = RENDER_ROTATION;
                                    if ((flags & FLAG_VANILLA_FACING) != 0) {
                                        rot.set(camQx, camQy, camQz, camQw);
                                    } else {
                                        rot.identity();
                                        particle.getFacingCameraMode().setRotation(rot, camera, tick);
                                    }
                                    if (roll != 0.0f) {
                                        rot.rotateZ(Mth.lerp(tick, sqp.ephemera$oRoll(), roll));
                                    }
                                    qx = rot.x; qy = rot.y; qz = rot.z; qw = rot.w;
                                }
                                int light = (directLight && (flags & FLAG_VANILLA_LIGHT) != 0 && p.ephemera$level() == cachedLevel)
                                    ? lightDirectRenderThread(particle, cachedLevel, px, py, pz)
                                    : p.ephemera$lightCoords(tick);
                                int color = ARGB.colorFromFloat(
                                    sqp.ephemera$alpha(), sqp.ephemera$rCol(), sqp.ephemera$gCol(), sqp.ephemera$bCol());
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
                                    (float) (x - camX), (float) (y - camY), (float) (z - camZ),
                                    qx, qy, qz, qw,
                                    quadSize,
                                    u0, u1, v0, v1,
                                    color,
                                    light
                                );
                                continue;
                            }
                            lastExtractedParticle = particle;
                            lastExtractedTick = tick;
                            lastExtractedQuadSize = quadSize;
                        } else {
                            lastExtractedParticle = null;
                        }
                        particle.extract(state, camera, tick);
                        occSnapshotValid = false;
                    } catch (Throwable t) {
                        CrashReport report = CrashReport.forThrowable(t, "Rendering Particle");
                        CrashReportCategory cat = report.addCategory("Particle being rendered");
                        cat.setDetail("Particle", particle::toString);
                        cat.setDetail("Particle Type", particleType::toString);
                        throw new ReportedException(report);
                    }
                    lastExtractedParticle = null;
                }
            }
            return true;
        } finally {
            lastQuadClass0 = cls0; lastQuadFlags0 = flags0;
            lastQuadClass1 = cls1; lastQuadFlags1 = flags1;
            lastExtractedParticle = null;
            groupFastActive = false;
            groupDepth = 0;
        }
    }

    private static int fastFloor(double v) {
        int i = (int) v;
        return v < i ? i - 1 : i;
    }
}
