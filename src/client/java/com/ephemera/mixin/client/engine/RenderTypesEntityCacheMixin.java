package com.ephemera.mixin.client.engine;

import com.ephemera.render.engine.RenderTypesEntityCache;
import java.util.function.BiFunction;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Avoids allocating a {@code com.mojang.datafixers.util.Pair<Identifier, Boolean>} on every mob
 * and player render call inside {@code RenderTypes.entityCutout}, {@code entityTranslucent}, and
 * {@code entityCutoutZOffset} (~45+ MB / 45s in crowded worlds and multiplayer lobbies). Cache
 * misses delegate directly to vanilla's memoized {@code BiFunction}. Stands down for Iris/Oculus.
 */
@Mixin(RenderTypes.class)
abstract class RenderTypesEntityCacheMixin {
    @Shadow @Final private static BiFunction<Identifier, Boolean, RenderType> ENTITY_CUTOUT;
    @Shadow @Final private static BiFunction<Identifier, Boolean, RenderType> ENTITY_TRANSLUCENT;
    @Shadow @Final private static BiFunction<Identifier, Boolean, RenderType> ENTITY_CUTOUT_Z_OFFSET;

    /**
     * @author Ephemera
     * @reason Avoids per-call Pair.of(Identifier, Boolean) allocation in Util.memoize.
     */
    @Overwrite
    public static RenderType entityCutout(Identifier texture, boolean outline) {
        return RenderTypesEntityCache.entityCutout(ENTITY_CUTOUT, texture, outline);
    }

    /**
     * @author Ephemera
     * @reason Avoids per-call Pair.of(Identifier, Boolean) allocation in Util.memoize.
     */
    @Overwrite
    public static RenderType entityTranslucent(Identifier texture, boolean outline) {
        return RenderTypesEntityCache.entityTranslucent(ENTITY_TRANSLUCENT, texture, outline);
    }

    /**
     * @author Ephemera
     * @reason Avoids per-call Pair.of(Identifier, Boolean) allocation in Util.memoize.
     */
    @Overwrite
    public static RenderType entityCutoutZOffset(Identifier texture, boolean outline) {
        return RenderTypesEntityCache.entityCutoutZOffset(ENTITY_CUTOUT_Z_OFFSET, texture, outline);
    }
}
