package com.ephemera.mixin.client.particle;

import com.ephemera.render.culling.ParticleCullingManager;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.Camera;
import net.minecraft.client.particle.QuadParticleGroup;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.state.level.ParticleGroupRenderState;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(QuadParticleGroup.class)
public abstract class QuadParticleCullingMixin {
    @WrapMethod(method = "extractRenderState")
    private ParticleGroupRenderState ephemera$scopeGroupCulling(Frustum frustum, Camera camera, float tick,
                                                                Operation<ParticleGroupRenderState> original) {
        boolean entered = ParticleCullingManager.beginGroup(frustum, camera);
        try {
            return original.call(frustum, camera, tick);
        } finally {
            if (entered) {
                ParticleCullingManager.endGroup();
            }
        }
    }

    // Replace vanilla's point-only rejection with the interpolated quad envelope for standard particles only.
    @WrapOperation(method = "extractRenderState", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/culling/Frustum;pointInFrustum(DDD)Z"))
    private boolean ephemera$deferPointTest(Frustum frustum, double x, double y, double z,
                                            Operation<Boolean> original,
                                            @Local SingleQuadParticle particle) {
        return ParticleCullingManager.shouldDeferPointTest(particle) || original.call(frustum, x, y, z);
    }

    // Keep @WrapWithCondition (not @WrapOperation) to avoid per-particle Object[] varargs & Float boxing.
    @WrapWithCondition(method = "extractRenderState", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/particle/SingleQuadParticle;extract(Lnet/minecraft/client/renderer/state/level/QuadParticleRenderState;Lnet/minecraft/client/Camera;F)V"))
    private boolean ephemera$extract(SingleQuadParticle particle, QuadParticleRenderState state, Camera camera, float tick,
                                     @Local(argsOnly = true) Frustum frustum) {
        return ParticleCullingManager.shouldExtract(particle, frustum, camera, tick);
    }
}
