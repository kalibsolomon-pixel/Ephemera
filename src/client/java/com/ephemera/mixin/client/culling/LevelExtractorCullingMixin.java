package com.ephemera.mixin.client.culling;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.culling.DrawDistanceLimits;
import com.ephemera.render.culling.EntityExtractPassCache;
import com.ephemera.render.culling.EntityOcclusionManager;
import com.ephemera.render.culling.RenderStatePool;
import com.ephemera.visuals.DynamicLightTracker;
import com.ephemera.visuals.HeldWorldLightTracker;
import com.ephemera.visuals.VisualsRuntime;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelExtractor.class)
public abstract class LevelExtractorCullingMixin {
    @Shadow @Final private LevelRenderer levelRenderer;
    @Shadow protected abstract boolean isEntityVisible(Entity entity, Frustum frustum, double camX, double camY, double camZ);
    @Unique private Frustum ephemera$particleFrustum;
    @Unique private Entity ephemera$extractCamEntity;
    @Unique private boolean ephemera$extractSkipCamEntity;

    /**
     * Evaluates vanilla's first-person camera-entity and non-camera local-player exclusions BEFORE
     * calling {@code isEntityVisible}, avoiding {@code EntityRenderDispatcher.getRenderer(localPlayer)}
     * and {@code AbstractClientPlayer.getSkin()} lookups for an entity that will immediately be skipped.
     * Uses primitive {@code @Redirect} + cached camera fields to avoid MixinExtras boxing/array
     * allocations ({@code Double}, {@code Object[]}, {@code LocalRefImpl}) on every entity every frame.
     */
    @Redirect(
        method = "extractVisibleEntities",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/extract/LevelExtractor;isEntityVisible(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/culling/Frustum;DDD)Z"
        )
    )
    private boolean ephemera$skipUnrenderedCameraEntity(
        LevelExtractor self, Entity entity, Frustum frustum, double camX, double camY, double camZ
    ) {
        Entity camEntity = this.ephemera$extractCamEntity;
        if (entity == camEntity && this.ephemera$extractSkipCamEntity) {
            return false;
        }
        if (entity instanceof LocalPlayer && camEntity != entity) {
            return false;
        }
        return this.isEntityVisible(entity, frustum, camX, camY, camZ);
    }

    @Redirect(
        method = "extract",
        at = @At(
            value = "NEW",
            target = "(Lnet/minecraft/client/renderer/culling/Frustum;)Lnet/minecraft/client/renderer/culling/Frustum;"
        )
    )
    private Frustum ephemera$reuseParticleFrustum(Frustum source) {
        Frustum reused = this.ephemera$particleFrustum;
        if (reused == null) {
            reused = new Frustum(source);
            this.ephemera$particleFrustum = reused;
        } else {
            reused.set(source);
        }
        return reused;
    }

    @Inject(method = "extract", at = @At("HEAD"))
    private void ephemera$begin(DeltaTracker tracker, Camera camera, float partialTick, CallbackInfo ci) {
        float heldTick = partialTick;
        if (tracker != null) {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            if (mc != null && mc.level != null && mc.player != null
                    && !mc.level.tickRateManager().isEntityFrozen(mc.player)) {
                heldTick = tracker.getGameTimeDeltaPartialTick(true);
            }
        }
        EntityOcclusionManager.beginFrame(camera, camera.getCullFrustum());
        var at = camera.position();
        long now = EntityOcclusionManager.frameTimeNs();
        VisualsRuntime.tickFrame(now);
        HeldWorldLightTracker.sampleForFrame(at, heldTick, EntityOcclusionManager.currentFrameId());
        DynamicLightTracker.tickFrame(net.minecraft.client.Minecraft.getInstance().level, now);
        DrawDistanceLimits.beginFrame(EphemeraCommon.config(), at.x, at.y, at.z);
    }
    @Inject(method = "extract", at = @At("RETURN"))
    private void ephemera$end(CallbackInfo ci) {
        RenderStatePool.endAllExtract();
        if (this.levelRenderer.entityRenderDispatcher() instanceof EntityExtractPassCache passCache) {
            passCache.ephemera$endExtractPass();
        }
        int sections = EphemeraCommon.config().diagnosticsHudOverlay
            ? ((LevelExtractor) (Object) this).countRenderedSections() : 0;
        EntityOcclusionManager.endFrame(sections);
    }
    @Inject(method = "extractVisibleEntities", at = @At("HEAD"))
    private void ephemera$beginEntityExtractPass(Camera camera, Frustum frustum, DeltaTracker tracker,
                                                 LevelRenderState state, CallbackInfo ci) {
        Entity camEntity = camera != null ? camera.entity() : null;
        this.ephemera$extractCamEntity = camEntity;
        this.ephemera$extractSkipCamEntity = camEntity != null && !camera.isDetached()
            && !(camEntity instanceof LivingEntity living && living.isSleeping());
        RenderStatePool.beginEntityExtract();
        if (EphemeraCommon.config().entityRendererDirectCache
            && this.levelRenderer.entityRenderDispatcher() instanceof EntityExtractPassCache passCache) {
            passCache.ephemera$beginExtractPass();
        }
    }
    @Inject(method = "extractVisibleEntities", at = @At("RETURN"))
    private void ephemera$endEntityExtractPass(CallbackInfo ci) {
        this.ephemera$extractCamEntity = null;
        this.ephemera$extractSkipCamEntity = false;
        RenderStatePool.endEntityExtract();
        if (this.levelRenderer.entityRenderDispatcher() instanceof EntityExtractPassCache passCache) {
            passCache.ephemera$endExtractPass();
        }
    }
    @Inject(method = "extractVisibleBlockEntities", at = @At("HEAD"))
    private void ephemera$beginBeExtractPass(CallbackInfo ci) {
        RenderStatePool.beginBlockEntityExtract();
    }
    @Inject(method = "extractVisibleBlockEntities", at = @At("RETURN"))
    private void ephemera$endBeExtractPass(CallbackInfo ci) {
        RenderStatePool.endBlockEntityExtract();
    }
    @Inject(method = "setLevel", at = @At("HEAD"))
    private void ephemera$world(ClientLevel level, CallbackInfo ci) {
        RenderStatePool.endAllExtract();
        if (this.levelRenderer.entityRenderDispatcher() instanceof EntityExtractPassCache passCache) {
            passCache.ephemera$endExtractPass();
        }
        EntityOcclusionManager.reset(level);
    }
}
