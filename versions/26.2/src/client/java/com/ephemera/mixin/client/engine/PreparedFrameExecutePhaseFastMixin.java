package com.ephemera.mixin.client.engine;

import java.util.Collections;
import java.util.List;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Eliminates per-phase {@code ImmutableCollections$ListItr} allocations inside
 * {@code FeatureRenderDispatcher$PreparedFrame.executePhase}: vanilla passes {@code List.of()} as
 * the default value to {@code groupsByPhase.getOrDefault(...)} and iterates it, allocating a fresh
 * {@code ListItr} on every empty render phase (~10× per frame). {@link Collections#emptyList()}
 * returns the singleton empty iterator with zero allocation.
 */
@Mixin(targets = "net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PreparedFrame")
abstract class PreparedFrameExecutePhaseFastMixin {
	@Redirect(
		method = "executePhase(Lnet/minecraft/client/renderer/feature/phase/FeatureRenderPhase;Lnet/minecraft/client/renderer/feature/FeatureFrameContext;)V",
		at = @At(value = "INVOKE", target = "Ljava/util/List;of()Ljava/util/List;"),
		require = 1
	)
	private List<?> ephemera$singletonEmptyPhaseList() {
		return Collections.emptyList();
	}
}
