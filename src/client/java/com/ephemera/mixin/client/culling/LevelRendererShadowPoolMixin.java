package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.ShadowPiecesListPool;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Stages extracted {@code EntityRenderState}s right before {@code LevelRenderer.submitFeatures}
 * clears {@code levelRenderState.entityRenderStates}. Their pooled {@code shadowPieces} lists
 * remain intact while {@code FeatureRenderDispatcher} prepares shadow geometry for the current
 * frame, and are recycled on the next {@link LevelRenderState#reset()}.
 */
@Mixin(LevelRenderer.class)
abstract class LevelRendererShadowPoolMixin {
	@Inject(
		method = "submitFeatures",
		at = @At(
			value = "INVOKE",
			target = "Ljava/util/List;clear()V",
			ordinal = 0
		)
	)
	private void ephemera$stageEntityShadowLists(
		LevelRenderState levelRenderState,
		SubmitNodeCollector submitNodeCollector,
		boolean renderOutline,
		CallbackInfo ci
	) {
		ShadowPiecesListPool.stageForRelease(levelRenderState.entityRenderStates);
	}
}
