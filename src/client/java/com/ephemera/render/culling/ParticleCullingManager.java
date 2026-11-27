package com.ephemera.render.culling;

import com.ephemera.EphemeraCommon;
import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.mixin.client.particle.CameraDepthAccessor;
import com.ephemera.mixin.client.particle.FrustumAccessor;
import com.ephemera.mixin.client.particle.ParticleAccessor;
import com.ephemera.mixin.client.particle.SingleQuadParticleAccessor;
import com.ephemera.render.terrain.FrustumFastCube;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.Arrays;
import java.util.Queue;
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
    private static final Quaternionf RENDER_ROTATION = new Quaternionf();
    private static final ThreadLocal<Quaternionf> ROTATION = ThreadLocal.withInitial(Quaternionf::new);
    private static volatile Thread renderThread;
    private static final long LIGHT_CACHE_TTL_NS = 50_000_000L; // 1 game tick (20 Hz); terrain/light edits invalidate immediately
    private static long lightEpoch = 1;
    private static long lastLightEpochNs;
    private static ClientLevel lastLightLevel;
    // Render-thread 1-entry MRU for clustered particles sharing a block cell (e.g. flames/smoke/splashes).
    private static long lastLightMruEpoch;
    private static int lastLightMruBx, lastLightMruBy, lastLightMruBz, lastLightMruValue;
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
    // Cached runtime compatibility gates: -1 = uninitialized, 0 = disabled, 1 = allowed.
    private static volatile int inlineExtractGate = -1;
    private static volatile int directLightGate = -1;
    // Only inherited vanilla quad extraction has the size contract used for the envelope.
    private static final ClassValue<Byte> QUAD_FLAGS = new ClassValue<>() {
        @Override protected Byte computeValue(Class<?> type) {
            if (!type.getName().startsWith("net.minecraft.client.particle.")) return (byte) 0;
            try {
                boolean std = true;
                boolean vanillaLight = true;
                boolean cleanHierarchy = true;
                for (Class<?> c = type; c != null && c != SingleQuadParticle.class; c = c.getSuperclass()) {
                    if (cleanHierarchy && ClientMixinIntrospection.hasForeignMixins(c)) {
                        cleanHierarchy = false;
                    }
                    for (var method : c.getDeclaredMethods()) {
                        String name = method.getName();
                        if (name.equals("extractRotatedQuad")) {
                            std = false;
                        } else if (name.equals("getLightCoords")
                                && method.getParameterCount() == 1
                                && method.getParameterTypes()[0] == float.class) {
                            vanillaLight = false;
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
                int flags = FLAG_STANDARD;
                if (vanillaLight) flags |= FLAG_VANILLA_LIGHT;
                if (vanillaFacing) flags |= FLAG_VANILLA_FACING;
                if (cleanHierarchy) flags |= FLAG_INLINE_CLASS_CLEAN;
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
        if (extracting && level == frameLevel && Thread.currentThread() == renderThread) {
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
            int value;
            if (LIGHT_EPOCHS[s] == epoch && LIGHT_KEYS[s] == key
                    && LIGHT_XS[s] == bx && LIGHT_YS[s] == by && LIGHT_ZS[s] == bz) {
                value = LIGHT_VALUES[s];
            } else {
                LIGHT_POS.set(bx, by, bz);
                value = level.hasChunkAt(LIGHT_POS) ? LightCoordsUtil.getLightCoords(level, LIGHT_POS) : 15728640;
                LIGHT_KEYS[s] = key; LIGHT_EPOCHS[s] = epoch; LIGHT_VALUES[s] = value;
                LIGHT_XS[s] = bx; LIGHT_YS[s] = by; LIGHT_ZS[s] = bz;
            }
            lastLightMruEpoch = epoch;
            lastLightMruBx = bx;
            lastLightMruBy = by;
            lastLightMruBz = bz;
            lastLightMruValue = value;
            return value;
        }
        if (!EphemeraCommon.config().particleLightmapCache || !Minecraft.getInstance().isSameThread()) {
            BlockPos pos = BlockPos.containing(x, y, z);
            return level.hasChunkAt(pos) ? LightCoordsUtil.getLightCoords(level, pos) : 15728640;
        }
        int bx = fastFloor(x), by = fastFloor(y), bz = fastFloor(z);
        LIGHT_POS.set(bx, by, bz);
        return level.hasChunkAt(LIGHT_POS) ? LightCoordsUtil.getLightCoords(level, LIGHT_POS) : 15728640;
    }

    /** Zero-alloc redirect target for {@code BlockPos.containing(DDD)} inside {@code Particle.getLightCoords}. */
    public static BlockPos acquireLightPos(ClientLevel level, double x, double y, double z) {
        if (extracting && level == frameLevel && frameLightmapCache && Thread.currentThread() == renderThread) {
            LIGHT_POS.set(fastFloor(x), fastFloor(y), fastFloor(z));
            return LIGHT_POS;
        }
        return BlockPos.containing(x, y, z);
    }

    /**
     * Zero-alloc redirect target for {@code ClientLevel.hasChunkAt(BlockPos)} inside
     * {@code Particle.getLightCoords}. On a light-cache hit, updates the 1-entry MRU and returns
     * {@code true} so {@link #getCachedLightCoords} returns the cached packed value directly (including
     * {@code 15728640} for unloaded chunks). On a miss where the chunk is unloaded, caches {@code 15728640}
     * immediately before vanilla jumps to its unloaded-chunk constant.
     */
    public static boolean hasChunkOrCacheHit(ClientLevel level, BlockPos pos) {
        if (pos == LIGHT_POS && extracting && level == frameLevel && frameLightmapCache
                && Thread.currentThread() == renderThread) {
            int bx = LIGHT_POS.getX(), by = LIGHT_POS.getY(), bz = LIGHT_POS.getZ();
            long epoch = lightEpoch;
            if (lastLightMruEpoch == epoch && lastLightMruBx == bx && lastLightMruBy == by && lastLightMruBz == bz) {
                return true;
            }
            long key = BlockPos.asLong(bx, by, bz);
            int s = (int) (key ^ key >>> 31 ^ key >>> 47) & 4095;
            if (LIGHT_EPOCHS[s] == epoch && LIGHT_KEYS[s] == key
                    && LIGHT_XS[s] == bx && LIGHT_YS[s] == by && LIGHT_ZS[s] == bz) {
                lastLightMruEpoch = epoch;
                lastLightMruBx = bx;
                lastLightMruBy = by;
                lastLightMruBz = bz;
                lastLightMruValue = LIGHT_VALUES[s];
                return true;
            }
            if (!level.hasChunkAt(LIGHT_POS)) {
                LIGHT_KEYS[s] = key; LIGHT_EPOCHS[s] = epoch; LIGHT_VALUES[s] = 15728640;
                LIGHT_XS[s] = bx; LIGHT_YS[s] = by; LIGHT_ZS[s] = bz;
                lastLightMruEpoch = epoch;
                lastLightMruBx = bx;
                lastLightMruBy = by;
                lastLightMruBz = bz;
                lastLightMruValue = 15728640;
                return false;
            }
            return true;
        }
        return level.hasChunkAt(pos);
    }

    /** Zero-alloc redirect target for {@code LightCoordsUtil.getLightCoords} inside {@code Particle.getLightCoords}. */
    public static int getCachedLightCoords(BlockAndLightGetter level, BlockPos pos) {
        if (pos == LIGHT_POS && extracting && level == frameLevel && frameLightmapCache
                && Thread.currentThread() == renderThread) {
            int bx = LIGHT_POS.getX(), by = LIGHT_POS.getY(), bz = LIGHT_POS.getZ();
            long epoch = lightEpoch;
            if (lastLightMruEpoch == epoch && lastLightMruBx == bx && lastLightMruBy == by && lastLightMruBz == bz) {
                return lastLightMruValue;
            }
            long key = BlockPos.asLong(bx, by, bz);
            int s = (int) (key ^ key >>> 31 ^ key >>> 47) & 4095;
            int value = LightCoordsUtil.getLightCoords(level, LIGHT_POS);
            LIGHT_KEYS[s] = key; LIGHT_EPOCHS[s] = epoch; LIGHT_VALUES[s] = value;
            LIGHT_XS[s] = bx; LIGHT_YS[s] = by; LIGHT_ZS[s] = bz;
            lastLightMruEpoch = epoch;
            lastLightMruBx = bx;
            lastLightMruBy = by;
            lastLightMruBz = bz;
            lastLightMruValue = value;
            return value;
        }
        return LightCoordsUtil.getLightCoords(level, pos);
    }

    /**
     * Direct render-thread lightmap lookup at uninterpolated particle coordinates {@code (px, py, pz)}
     * matching {@code Particle.getLightCoords(float)} exactly (preserving the unloaded-chunk
     * {@code 15728640} fallback, 1-entry MRU, and 4096-entry cache without {@code BlockPos} allocation
     * or repeated thread/level checks).
     */
    private static int lightDirectRenderThread(ClientLevel level, double px, double py, double pz) {
        int bx = fastFloor(px), by = fastFloor(py), bz = fastFloor(pz);
        long epoch = lightEpoch;
        if (lastLightMruEpoch == epoch && lastLightMruBx == bx && lastLightMruBy == by && lastLightMruBz == bz) {
            return lastLightMruValue;
        }
        long key = BlockPos.asLong(bx, by, bz);
        int s = (int) (key ^ key >>> 31 ^ key >>> 47) & 4095;
        int value;
        if (LIGHT_EPOCHS[s] == epoch && LIGHT_KEYS[s] == key
                && LIGHT_XS[s] == bx && LIGHT_YS[s] == by && LIGHT_ZS[s] == bz) {
            value = LIGHT_VALUES[s];
        } else {
            LIGHT_POS.set(bx, by, bz);
            value = level.hasChunkAt(LIGHT_POS) ? LightCoordsUtil.getLightCoords(level, LIGHT_POS) : 15728640;
            LIGHT_KEYS[s] = key; LIGHT_EPOCHS[s] = epoch; LIGHT_VALUES[s] = value;
            LIGHT_XS[s] = bx; LIGHT_YS[s] = by; LIGHT_ZS[s] = bz;
        }
        lastLightMruEpoch = epoch;
        lastLightMruBx = bx;
        lastLightMruBy = by;
        lastLightMruBz = bz;
        lastLightMruValue = value;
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
        // Lazy camera reads happen inside the first standard particle's try/catch so any throwing
        // camera hook stays inside vanilla's ReportedException boundary, and a live camera move on
        // the same Camera instance rechecks occlusion readiness instead of reusing stale eye proofs.
        boolean camResolved = false;
        boolean rotResolved = false;
        int maxPerSheet = frameMaxPerSheet;
        boolean inlineExtract = isInlineExtractAllowed();
        boolean directLight = inlineExtract && frameLightmapCache && frameLevel != null && isDirectLightAllowed();
        ClientLevel cachedLevel = frameLevel;
        // 2-entry local class MRU in registers: handles alternating particle pairs (e.g. Flame + Smoke)
        // with zero static writes or Thread.currentThread() calls.
        Class<?> cls0 = lastQuadClass0, cls1 = lastQuadClass1;
        byte flags0 = lastQuadFlags0, flags1 = lastQuadFlags1;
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
                    flags = flags1;
                } else {
                    flags = QUAD_FLAGS.get(cls);
                    cls1 = cls0; flags1 = flags0;
                    cls0 = cls; flags0 = flags;
                }
                ParticleAccessor p = (ParticleAccessor) particle;
                if ((flags & FLAG_STANDARD) == 0) {
                    lastExtractedParticle = null;
                    if (!frustum.pointInFrustum(p.ephemera$x(), p.ephemera$y(), p.ephemera$z())) {
                        continue;
                    }
                    try {
                        particle.extract(state, camera, tick);
                    } catch (Throwable t) {
                        CrashReport report = CrashReport.forThrowable(t, "Rendering Particle");
                        CrashReportCategory cat = report.addCategory("Particle being rendered");
                        cat.setDetail("Particle", particle::toString);
                        cat.setDetail("Particle Type", particleType::toString);
                        throw new ReportedException(report);
                    }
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
                        float quadSize = particle.getQuadSize(tick);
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
                            if (fastCube != null) {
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
                            if (occlusionReady && EntityOcclusionManager.particleOccludedFast(particle, x, y, z, radius, depthForOcc)) {
                                continue;
                            }
                            SingleQuadParticleAccessor sqp = (SingleQuadParticleAccessor) particle;
                            SingleQuadParticle.Layer layer = sqp.ephemera$layer();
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
                                    ? lightDirectRenderThread(cachedLevel, px, py, pz)
                                    : p.ephemera$lightCoords(tick);
                                int color = ARGB.colorFromFloat(
                                    sqp.ephemera$alpha(), sqp.ephemera$rCol(), sqp.ephemera$gCol(), sqp.ephemera$bCol());
                                state.add(
                                    layer,
                                    (float) (x - camX), (float) (y - camY), (float) (z - camZ),
                                    qx, qy, qz, qw,
                                    quadSize,
                                    sqp.ephemera$u0(), sqp.ephemera$u1(), sqp.ephemera$v0(), sqp.ephemera$v1(),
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
