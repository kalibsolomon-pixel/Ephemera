package com.ephemera.mixin.client.particle;

import com.ephemera.render.culling.QuadParticleStateDirectAccess;
import java.util.Map;
import java.util.function.Function;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eliminates repeated {@code Map.computeIfAbsent(layer, lambda)} lookups inside
 * {@link QuadParticleRenderState#add} using a 3-slot inline MRU cache (covering all three vanilla
 * particle layers — {@code TERRAIN}, {@code OPAQUE}, {@code TRANSLUCENT} — without thrashing when
 * particle layers interleave) and exposes direct storage lookup + batched count updates for
 * {@link com.ephemera.render.culling.ParticleCullingManager}.
 */
@Mixin(QuadParticleRenderState.class)
abstract class QuadParticleRenderStateLayerCacheMixin implements QuadParticleStateDirectAccess {
	@Shadow @Final private Map<SingleQuadParticle.Layer, ?> particles;
	@Shadow private int particleCount;

	@Unique private SingleQuadParticle.Layer ephemera$layer0;
	@Unique private Object ephemera$storage0;
	@Unique private SingleQuadParticle.Layer ephemera$layer1;
	@Unique private Object ephemera$storage1;
	@Unique private SingleQuadParticle.Layer ephemera$layer2;
	@Unique private Object ephemera$storage2;

	@Override
	public @Nullable Object ephemera$storageForLayer(SingleQuadParticle.Layer layer) {
		if (layer == ephemera$layer0 && ephemera$storage0 != null) {
			return ephemera$storage0;
		}
		if (layer == ephemera$layer1 && ephemera$storage1 != null) {
			SingleQuadParticle.Layer l = ephemera$layer1;
			Object s = ephemera$storage1;
			ephemera$layer1 = ephemera$layer0;
			ephemera$storage1 = ephemera$storage0;
			ephemera$layer0 = l;
			ephemera$storage0 = s;
			return s;
		}
		if (layer == ephemera$layer2 && ephemera$storage2 != null) {
			SingleQuadParticle.Layer l = ephemera$layer2;
			Object s = ephemera$storage2;
			ephemera$layer2 = ephemera$layer1;
			ephemera$storage2 = ephemera$storage1;
			ephemera$layer1 = ephemera$layer0;
			ephemera$storage1 = ephemera$storage0;
			ephemera$layer0 = l;
			ephemera$storage0 = s;
			return s;
		}
		Object storage = this.particles.get(layer);
		if (storage != null) {
			ephemera$layer2 = ephemera$layer1;
			ephemera$storage2 = ephemera$storage1;
			ephemera$layer1 = ephemera$layer0;
			ephemera$storage1 = ephemera$storage0;
			ephemera$layer0 = layer;
			ephemera$storage0 = storage;
		}
		return storage;
	}

	@Override
	public void ephemera$addParticleCount(int delta) {
		this.particleCount += delta;
	}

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
		if (key == ephemera$layer0 && ephemera$storage0 != null) {
			return ephemera$storage0;
		}
		if (key == ephemera$layer1 && ephemera$storage1 != null) {
			SingleQuadParticle.Layer l = ephemera$layer1;
			Object s = ephemera$storage1;
			ephemera$layer1 = ephemera$layer0;
			ephemera$storage1 = ephemera$storage0;
			ephemera$layer0 = l;
			ephemera$storage0 = s;
			return s;
		}
		if (key == ephemera$layer2 && ephemera$storage2 != null) {
			SingleQuadParticle.Layer l = ephemera$layer2;
			Object s = ephemera$storage2;
			ephemera$layer2 = ephemera$layer1;
			ephemera$storage2 = ephemera$storage1;
			ephemera$layer1 = ephemera$layer0;
			ephemera$storage1 = ephemera$storage0;
			ephemera$layer0 = l;
			ephemera$storage0 = s;
			return s;
		}
		Object storage = map.computeIfAbsent(key, mappingFunction);
		if (key instanceof SingleQuadParticle.Layer layer && storage != null) {
			ephemera$layer2 = ephemera$layer1;
			ephemera$storage2 = ephemera$storage1;
			ephemera$layer1 = ephemera$layer0;
			ephemera$storage1 = ephemera$storage0;
			ephemera$layer0 = layer;
			ephemera$storage0 = storage;
		}
		return storage;
	}

	@Inject(method = "clear", at = @At("HEAD"))
	private void ephemera$clearLayerCache(CallbackInfo ci) {
		ephemera$layer0 = null;
		ephemera$storage0 = null;
		ephemera$layer1 = null;
		ephemera$storage1 = null;
		ephemera$layer2 = null;
		ephemera$storage2 = null;
	}
}
