package com.ephemera.mixin.client.engine;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.List;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.PostChain;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Skips allocating a temporary {@code HashSet<>(this.appliedPostEffects)} in MC 26.3's
 * {@link GameRenderer#preparePostEffects(List)} (~55 MB / 8s in steady-state gameplay) when no
 * post-processing effects are requested or currently active.
 */
@Mixin(GameRenderer.class)
abstract class GameRendererPostEffectsFastMixin {
	@Shadow @Final private List<PostChain> appliedPostEffects;
	@Shadow @Final private List<Identifier> failedPostEffects;
	@Shadow private boolean shouldResetFailedPostEffects;

	@WrapOperation(
		method = "render",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/GameRenderer;preparePostEffects(Ljava/util/List;)V"
		)
	)
	private void ephemera$skipEmptyPreparePostEffects(GameRenderer instance, List<Identifier> postEffects,
			Operation<Void> original) {
		if (postEffects.isEmpty() && this.appliedPostEffects.isEmpty()) {
			if (this.shouldResetFailedPostEffects) {
				this.failedPostEffects.clear();
				this.shouldResetFailedPostEffects = false;
			}
			return;
		}
		original.call(instance, postEffects);
	}
}
