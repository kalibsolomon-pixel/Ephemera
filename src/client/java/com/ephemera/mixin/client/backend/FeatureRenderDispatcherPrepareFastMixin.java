package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.FeatureRendererMapFastAccess;
import com.ephemera.render.backend.IdentityMapFastEntrySet;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.feature.FeatureRenderer;
import net.minecraft.client.renderer.feature.FeatureRendererMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eliminates per-frame {@code IdentityHashMap$EntryIterator} and {@code EntryIterator$Entry}
 * allocations inside {@link FeatureRenderDispatcher#prepareFrameWithContext} (~2.1 MB/6 s saved in
 * crowded scenes) by snapshotting entries through {@link IdentityMapFastEntrySet}, restricts the
 * {@code beginPrepare}/{@code finishPrepare} sweeps to only feature renderers that override those
 * hooks, and short-circuits {@link FeatureRenderDispatcher#renderAllFeatures(SubmitNodeStorage)}
 * when the storage is empty.
 */
@Mixin(FeatureRenderDispatcher.class)
abstract class FeatureRenderDispatcherPrepareFastMixin {
	@Unique
	private final IdentityMapFastEntrySet<Object, Object> ephemera$featureEntryView = new IdentityMapFastEntrySet<>();

	@Inject(method = "renderAllFeatures(Lnet/minecraft/client/renderer/SubmitNodeStorage;)V", at = @At("HEAD"), cancellable = true, require = 0)
	private void ephemera$skipEmptyRenderAllFeatures(SubmitNodeStorage storage, CallbackInfo ci) {
		if (storage.getSubmitsPerOrder().isEmpty()) {
			ci.cancel();
		}
	}

	@Redirect(
		method = "prepareFrameWithContext",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/feature/FeatureRendererMap;values()Ljava/lang/Iterable;", ordinal = 0)
	)
	private Iterable<FeatureRenderer<?>> ephemera$onlyBeginPrepareRenderers(FeatureRendererMap map) {
		if ((Object) map instanceof FeatureRendererMapFastAccess fast) {
			return fast.ephemera$beginPrepareValues();
		}
		return map.values();
	}

	@Redirect(
		method = "prepareFrameWithContext",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/feature/FeatureRendererMap;values()Ljava/lang/Iterable;", ordinal = 1)
	)
	private Iterable<FeatureRenderer<?>> ephemera$onlyFinishPrepareRenderers(FeatureRendererMap map) {
		if ((Object) map instanceof FeatureRendererMapFastAccess fast) {
			return fast.ephemera$finishPrepareValues();
		}
		return map.values();
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	@Redirect(
		method = "prepareFrameWithContext",
		at = @At(value = "INVOKE", target = "Ljava/util/Map;entrySet()Ljava/util/Set;")
	)
	private Set ephemera$fastFeatureEntries(Map map) {
		return this.ephemera$featureEntryView.snapshot(map);
	}
}
