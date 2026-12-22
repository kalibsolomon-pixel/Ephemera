package com.ephemera.mixin.client.particle;

import com.ephemera.engine.client.TickSpreader;
import com.ephemera.render.culling.ParticleCullingManager;
import com.ephemera.render.instancing.ParticleGpuSnapshot;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.ItemPickupParticleGroup;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.particle.ParticleGroup;
import net.minecraft.client.particle.ParticleRenderType;
import java.util.Map;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.state.level.ParticlesRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ParticleEngine.class)
public abstract class ParticleEngineCullingMixin {
    @Shadow @Final private Map<ParticleRenderType, ParticleGroup<?>> particles;
    @Unique private int ephemera$quadCount = Integer.MAX_VALUE;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void ephemera$loadPickupRenderStates(CallbackInfo ci) {
        // Resolve both private render records during loading. Otherwise Fabric reads and
        // transforms them on the render thread after the first pickup's mouse sample.
        ItemPickupParticleGroup.class.getDeclaredClasses();
    }

    @Inject(method = "extract", at = @At("HEAD"))
    private void ephemera$begin(ParticlesRenderState state, Frustum frustum, Camera camera, float partialTick, CallbackInfo ci) {
        ParticleCullingManager.beginFrame(camera, ephemera$quadCount);
    }
    @Inject(method = {"extract", "setLevel", "clearParticles"}, at = @At("RETURN"))
    private void ephemera$end(CallbackInfo ci) { ParticleCullingManager.endFrame(); }

    @ModifyVariable(method = "extract", at = @At("HEAD"), argsOnly = true)
    private float ephemera$holdUntilTicked(float partialTick) {
        return TickSpreader.particlePartial(partialTick);
    }

    /** After emitters and queued particles joined their groups: a new simulation revision. */
    @Inject(method = "tick", at = @At("RETURN"))
    private void ephemera$snapshotRevision(CallbackInfo ci) {
        // Sheets can be shared by different groups. Count their combined upper bound once per tick.
        int count = 0;
        for (ParticleGroup<?> group : particles.values()) {
            if (group instanceof net.minecraft.client.particle.QuadParticleGroup) count += group.size();
        }
        ephemera$quadCount = count;
        ParticleGpuSnapshot.onTick();
    }

    @Inject(method = {"setLevel", "clearParticles"}, at = @At("HEAD"))
    private void ephemera$dropSnapshots(CallbackInfo ci) { ParticleGpuSnapshot.invalidateAll(); }
}
