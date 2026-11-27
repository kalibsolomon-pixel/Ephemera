package com.ephemera.mixin.client.particle;

import java.util.Map;
import java.util.function.Function;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eliminates repeated {@code Map.computeIfAbsent(layer, lambda)} lookups inside
 * {@link QuadParticleRenderState#add} by caching the most recently used layer's storage
 * per {@link QuadParticleRenderState} instance.
 */
@Mixin(QuadParticleRenderState.class)
abstract class QuadParticleRenderStateLayerCacheMixin {
	@Unique private SingleQuadParticle.Layer ephemera$lastLayer;
	@Unique private Object ephemera$lastStorage;

	@SuppressWarnings({"rawtypes", "unchecked"})
	@Redirect(
		method = "add",
		at = @At(
			value = "INVOKE",
			target = "Ljava/util/Map;computeIfAbsent(Ljava/lang/Object;Ljava/util/function/Function;)Ljava/lang/Object;"
		),
		require = 1
	)
	private Object ephemera$cacheLayerStorage(Map map, Object key, Function mappingFunction) {
		if (key == ephemera$lastLayer && ephemera$lastStorage != null) {
			return ephemera$lastStorage;
		}
		Object storage = map.computeIfAbsent(key, mappingFunction);
		if (key instanceof SingleQuadParticle.Layer layer) {
			ephemera$lastLayer = layer;
			ephemera$lastStorage = storage;
		}
		return storage;
	}

	@Inject(method = "clear", at = @At("HEAD"))
	private void ephemera$clearLayerCache(CallbackInfo ci) {
		ephemera$lastLayer = null;
		ephemera$lastStorage = null;
	}
}
