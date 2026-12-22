package com.ephemera.mixin.client.particle;

import com.ephemera.mixin.client.fastwrite.QuadParticleStorageAccess;
import com.ephemera.render.culling.QuadParticleStateDirectAccess;
import com.ephemera.render.instancing.ParticleGpuFrame;
import com.ephemera.render.instancing.ParticleGpuRunHolder;
import java.util.Arrays;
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
 * {@link com.ephemera.render.culling.ParticleCullingManager}. Also holds this frame's GPU-instanced
 * particle runs per layer ({@link ParticleGpuRunHolder}).
 */
@Mixin(QuadParticleRenderState.class)
abstract class QuadParticleRenderStateLayerCacheMixin implements QuadParticleStateDirectAccess, ParticleGpuRunHolder {
	@Shadow @Final private Map<SingleQuadParticle.Layer, ?> particles;
	@Shadow private int particleCount;

	@Unique private SingleQuadParticle.Layer ephemera$layer0;
	@Unique private Object ephemera$storage0;
	@Unique private SingleQuadParticle.Layer ephemera$layer1;
	@Unique private Object ephemera$storage1;
	@Unique private SingleQuadParticle.Layer ephemera$layer2;
	@Unique private Object ephemera$storage2;
	@Unique private ParticleGpuFrame.Run[] ephemera$gpuRuns = new ParticleGpuFrame.Run[4];
	@Unique private int ephemera$gpuRunCount;
	@Unique private long ephemera$gpuRunFrame = -1L;

	@Override
	public @Nullable Object ephemera$storageForLayer(SingleQuadParticle.Layer layer) {
		if (layer == ephemera$layer0) {
			return ephemera$storage0;
		}
		if (layer == ephemera$layer1) {
			return ephemera$storage1;
		}
		if (layer == ephemera$layer2) {
			return ephemera$storage2;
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

	@Override
	public ParticleGpuFrame.@Nullable Run ephemera$gpuRun(SingleQuadParticle.Layer layer) {
		if (ephemera$gpuRunFrame != ParticleGpuFrame.frame()) {
			return null;
		}
		for (int i = 0; i < ephemera$gpuRunCount; i++) {
			ParticleGpuFrame.Run run = ephemera$gpuRuns[i];
			if (run.layer == layer) {
				return run;
			}
		}
		return null;
	}

	@Override
	public void ephemera$addGpuRun(ParticleGpuFrame.Run run) {
		long frame = ParticleGpuFrame.frame();
		if (ephemera$gpuRunFrame != frame) {
			ephemera$gpuRunFrame = frame;
			ephemera$gpuRunCount = 0;
		}
		if (ephemera$gpuRunCount == ephemera$gpuRuns.length) {
			ephemera$gpuRuns = Arrays.copyOf(ephemera$gpuRuns, ephemera$gpuRunCount * 2);
		}
		ephemera$gpuRuns[ephemera$gpuRunCount++] = run;
	}

	@Override
	public boolean ephemera$hasGpuRuns() {
		return ephemera$gpuRunFrame == ParticleGpuFrame.frame() && ephemera$gpuRunCount > 0;
	}

	@Override
	public void ephemera$ensureLayer(SingleQuadParticle.Layer layer) {
		if (this.particles.get(layer) != null) {
			return;
		}
		// Creates the storage through vanilla's own computeIfAbsent, then drops the placeholder quad.
		((QuadParticleRenderState) (Object) this).add(layer, 0f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 0, 0);
		if (this.particles.get(layer) instanceof QuadParticleStorageAccess storage) {
			storage.ephemera$setCount(storage.ephemera$count() - 1);
		}
		this.particleCount--;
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
			return ephemera$storage1;
		}
		if (key == ephemera$layer2 && ephemera$storage2 != null) {
			return ephemera$storage2;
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
		for (int i = 0; i < ephemera$gpuRunCount; i++) {
			ephemera$gpuRuns[i] = null;
		}
		ephemera$gpuRunCount = 0;
		ephemera$layer0 = null;
		ephemera$storage0 = null;
		ephemera$layer1 = null;
		ephemera$storage1 = null;
		ephemera$layer2 = null;
		ephemera$storage2 = null;
	}
}
