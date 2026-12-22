package com.ephemera.mixin.client.particle;

import com.ephemera.render.culling.ParticleCullingManager;
import com.ephemera.render.instancing.ParticleGpuSnapshot;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.particle.ParticleGroup;
import net.minecraft.client.particle.ParticleRenderType;
import net.minecraft.client.particle.QuadParticleGroup;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.state.level.ParticleGroupRenderState;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Single-pass hoisted render-thread particle culling loop for {@link QuadParticleGroup#extractRenderState}.
 * Called once per particle group (not per particle), eliminating per-particle mixin hook dispatch,
 * repeated thread checks, and double class-cache probes while keeping virtual {@code SingleQuadParticle.extract}
 * (preserving Sodium's {@code sodium$tickSprite}) and vanilla's exact {@code ReportedException} boundary.
 * Each group also carries its tick snapshot for the GPU-instanced particle path.
 */
@Mixin(QuadParticleGroup.class)
public abstract class QuadParticleCullingMixin extends ParticleGroup<SingleQuadParticle> {
    @Shadow @Final private ParticleRenderType particleType;
    @Shadow @Final private QuadParticleRenderState particleTypeRenderState;
    @Unique private final ParticleGpuSnapshot ephemera$gpuSnapshot = new ParticleGpuSnapshot();

    protected QuadParticleCullingMixin(ParticleEngine engine) {
        super(engine);
    }

    @WrapMethod(method = "extractRenderState")
    private ParticleGroupRenderState ephemera$extractGroupFast(
        Frustum frustum,
        Camera camera,
        float tick,
        Operation<ParticleGroupRenderState> original
    ) {
        if (ParticleCullingManager.extractQuadGroupFast(
                this.particles, this.particleTypeRenderState, this.particleType, frustum, camera, tick, this.ephemera$gpuSnapshot)) {
            return this.particleTypeRenderState;
        }
        return original.call(frustum, camera, tick);
    }
}
