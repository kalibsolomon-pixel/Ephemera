package com.ephemera.mixin.client.engine;

import java.util.Collections;
import java.util.List;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(targets = "net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PreparedFrame")
abstract class PreparedFrameExecutePhaseFastMixin {
	// The three-argument overload delegates here. Only this overload iterates the fallback list.
	@Redirect(
		method = "executePhase(Lnet/minecraft/client/renderer/feature/phase/FeatureRenderPhase;Lnet/minecraft/client/renderer/feature/FeatureFrameContext;Lnet/minecraft/client/renderer/oit/OitStage;Lcom/mojang/renderpearl/api/commands/RenderPass;)V",
		at = @At(value = "INVOKE", target = "Ljava/util/List;of()Ljava/util/List;"),
		require = 1
	)
	private List<?> ephemera$singletonEmptyPhaseList() {
		return Collections.emptyList();
	}
}
