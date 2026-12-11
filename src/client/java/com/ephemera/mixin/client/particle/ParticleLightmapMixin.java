package com.ephemera.mixin.client.particle;

import com.ephemera.render.culling.ParticleCullingManager;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.Particle;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockAndLightGetter;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Zero-allocation lightmap cache for {@link Particle#getLightCoords(float)}. Replaces {@code @WrapMethod}
 * (which allocated a MixinExtras {@code Operation} lambda and boxed {@code Integer} per particle) with
 * three primitive {@code @Redirect}s sharing a render-thread {@code MutableBlockPos} and 1-entry MRU +
 * 4096-entry light table, preserving {@code FlameParticle}'s {@code super.getLightCoords} call and
 * third-party {@code @Inject(RETURN)} dynamic-light hooks.
 */
@Mixin(Particle.class)
public abstract class ParticleLightmapMixin {
    @Shadow @Final protected ClientLevel level;

    @Redirect(
        method = "getLightCoords",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/core/BlockPos;containing(DDD)Lnet/minecraft/core/BlockPos;"),
        require = 1
    )
    private BlockPos ephemera$acquireLightPos(double x, double y, double z) {
        return ParticleCullingManager.acquireLightPos((Particle) (Object) this, this.level, x, y, z);
    }

    @Redirect(
        method = "getLightCoords",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel;hasChunkAt(Lnet/minecraft/core/BlockPos;)Z"),
        require = 1
    )
    private boolean ephemera$hasChunkOrCacheHit(ClientLevel level, BlockPos pos) {
        return ParticleCullingManager.hasChunkOrCacheHit((Particle) (Object) this, level, pos);
    }

    @Redirect(
        method = "getLightCoords",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/util/LightCoordsUtil;getLightCoords(Lnet/minecraft/world/level/BlockAndLightGetter;Lnet/minecraft/core/BlockPos;)I"),
        require = 1
    )
    private int ephemera$cachedLightCoords(BlockAndLightGetter level, BlockPos pos, @Local(argsOnly = true) float partialTick) {
        return ParticleCullingManager.getCachedLightCoords((Particle) (Object) this, level, pos, partialTick);
    }
}
