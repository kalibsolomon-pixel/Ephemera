package com.ephemera.mixin.client.culling;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.culling.FastShadowCache;
import com.ephemera.visuals.IrisCompatService;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(EntityRenderer.class)
public abstract class ShadowGroundCacheMixin<S extends EntityRenderState> {
    @Shadow
    protected abstract float getShadowRadius(S state);

    @Shadow
    protected abstract float getShadowStrength(S state);

    @Shadow
    private void extractShadowPiece(EntityRenderState state, Level level, float strength,
                                    BlockPos.MutableBlockPos pos, ChunkAccess chunk) {
        throw new AssertionError();
    }

    /**
     * @author Ephemera
     * @reason Eliminates per-entity {@code CallbackInfo} allocations (~21 MB / 6s in dense crowds)
     *         from the previous cancellable {@code @Inject} while preserving exact vanilla shadow
     *         radius/strength math and falling back to vanilla's loop when disabled or off-thread.
     */
    @Overwrite
    private void extractShadow(S state, Minecraft minecraft, Level level) {
        state.shadowPieces.clear();
        if (minecraft.options.entityShadows().get() && !state.isInvisible
                && !IrisCompatService.INSTANCE.suppressesVanillaEntityShadows()) {
            float shadowRadius = Math.min(this.getShadowRadius(state), 32.0f);
            state.shadowRadius = shadowRadius;
            if (shadowRadius > 0.0f) {
                double distSq = state.distanceToCameraSq;
                float pow = (float) ((1.0 - distSq / 256.0) * (double) this.getShadowStrength(state));
                if (pow > 0.0f) {
                    int x0 = Mth.floor(state.x - (double) shadowRadius);
                    int x1 = Mth.floor(state.x + (double) shadowRadius);
                    int z0 = Mth.floor(state.z - (double) shadowRadius);
                    int z1 = Mth.floor(state.z + (double) shadowRadius);
                    float radiusY = Math.min(pow / 0.5f - 1.0f, shadowRadius);
                    int y0 = Mth.floor(state.y - (double) radiusY);
                    int y1 = Mth.floor(state.y);
                    if (FastShadowCache.tryExtractWholeShadow(state, level, shadowRadius, pow, x0, x1, y0, y1, z0, z1)) {
                        return;
                    }
                    if (EphemeraCommon.config().entityRendererDirectCache && level == minecraft.level && minecraft.isSameThread()) {
                        BlockPos.MutableBlockPos pos = FastShadowCache.fallbackPos();
                        for (int z = z0; z <= z1; z++) {
                            for (int x = x0; x <= x1; x++) {
                                pos.set(x, 0, z);
                                ChunkAccess chunk = level.getChunk(pos);
                                for (int y = y0; y <= y1; y++) {
                                    pos.setY(y);
                                    if (!FastShadowCache.extract(state, level, pow, pos, chunk)) {
                                        this.extractShadowPiece(state, level, pow, pos, chunk);
                                    }
                                }
                            }
                        }
                        return;
                    }
                    BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
                    for (int z = z0; z <= z1; z++) {
                        for (int x = x0; x <= x1; x++) {
                            pos.set(x, 0, z);
                            ChunkAccess chunk = level.getChunk(pos);
                            for (int y = y0; y <= y1; y++) {
                                pos.setY(y);
                                this.extractShadowPiece(state, level, pow, pos, chunk);
                            }
                        }
                    }
                }
            }
        } else {
            state.shadowRadius = 0.0f;
        }
    }
}
