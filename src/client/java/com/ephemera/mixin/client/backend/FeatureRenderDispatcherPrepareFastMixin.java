package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.IdentityMapFastEntrySet;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eliminates per-frame {@code IdentityHashMap$EntryIterator} and {@code EntryIterator$Entry}
 * allocations inside {@link FeatureRenderDispatcher#prepareFrameWithContext} (~2.1 MB/6 s saved in
 * crowded scenes) by snapshotting entries through {@link IdentityMapFastEntrySet}, and short-circuits
 * {@link FeatureRenderDispatcher#renderAllFeatures(SubmitNodeStorage)} when the storage is empty
 * (e.g. {@code ScreenEffectRenderer} on normal frames when the player is not on fire or suffocating).
 */
@Mixin(FeatureRenderDispatcher.class)
abstract class FeatureRenderDispatcherPrepareFastMixin {
	@Unique
	private final IdentityMapFastEntrySet<Object, Object> ephemera$featureEntryView = new IdentityMapFastEntrySet<>();

	@Inject(method = "renderAllFeatures", at = @At("HEAD"), cancellable = true)
	private void ephemera$skipEmptyRenderAllFeatures(SubmitNodeStorage storage, CallbackInfo ci) {
		if (storage.getSubmitsPerOrder().isEmpty()) {
			ci.cancel();
		}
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
