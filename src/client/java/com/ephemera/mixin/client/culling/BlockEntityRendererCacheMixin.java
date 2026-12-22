package com.ephemera.mixin.client.culling;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.culling.RenderStatePool;
import com.ephemera.render.culling.RendererTypeCache;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.google.common.collect.ImmutableMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.Map;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.world.level.block.entity.BlockEntityType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BlockEntityRenderDispatcher.class)
public abstract class BlockEntityRendererCacheMixin {
    @Shadow private Map<BlockEntityType<?>, BlockEntityRenderer<?, ?>> renderers;
    @Unique private long ephemera$generation;
    // Missing keys never retain this dispatcher through a global BlockEntityType.
    @Unique private final ReferenceOpenHashSet<Object> ephemera$missing = new ReferenceOpenHashSet<>();
    @Unique private Map<?, ?> ephemera$missingMap;

    @WrapOperation(method = {
            "getRenderer(Lnet/minecraft/world/level/block/entity/BlockEntity;)Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderer;",
            "getRenderer(Lnet/minecraft/client/renderer/blockentity/state/BlockEntityRenderState;)Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderer;"
    }, at = @At(value = "INVOKE", target = "Ljava/util/Map;get(Ljava/lang/Object;)Ljava/lang/Object;"))
    private Object ephemera$renderer(Map<?, ?> map, Object type, Operation<Object> original) {
        if (!EphemeraCommon.config().blockEntityRendererDirectCache || !(type instanceof RendererTypeCache cache)) return original.call(map, type);
        Object renderer = cache.ephemera$renderer(this, ephemera$generation);
        if (renderer != null) return renderer;
        boolean immutable = map == renderers && map instanceof ImmutableMap<?, ?>;
        if (immutable) {
            if (map != ephemera$missingMap) {
                ephemera$missing.clear();
                ephemera$missingMap = map;
            }
            if (ephemera$missing.contains(type)) return null;
        }
        renderer = original.call(map, type);
        if (renderer != null) cache.ephemera$renderer(this, ephemera$generation, renderer);
        else if (immutable) ephemera$missing.add(type);
        return renderer;
    }
    @Inject(method = "onResourceManagerReload", at = @At("HEAD"))
    private void ephemera$reloadHead(CallbackInfo ci) {
        ephemera$missing.clear();
        ephemera$missingMap = null;
        for (BlockEntityType<?> type : renderers.keySet()) ((RendererTypeCache) type).ephemera$clearRenderer();
        ephemera$generation++;
    }

    @Inject(method = "onResourceManagerReload", at = @At("RETURN"))
    private void ephemera$reloadReturn(CallbackInfo ci) {
        ephemera$generation++;
        RenderStatePool.clear();
    }
}
