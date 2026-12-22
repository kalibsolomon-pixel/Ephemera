package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.RenderStatePool;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Stages extracted {@code EntityRenderState}s and {@code BlockEntityRenderState}s right before
 * {@code LevelRenderer.submitFeatures} clears the frame lists. Their pooled states (and
 * {@code shadowPieces} lists for non-pooled entity types) stay intact while
 * {@code FeatureRenderDispatcher} prepares geometry for the current frame, and are reset +
 * recycled on the next {@link LevelRenderState#reset()}.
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
		RenderStatePool.stageEntities(levelRenderState.entityRenderStates);
	}

	@Inject(
		method = "submitFeatures",
		at = @At(
			value = "INVOKE",
			target = "Ljava/util/List;clear()V",
			ordinal = 1
		)
	)
	private void ephemera$stageBlockEntityStates(
		LevelRenderState levelRenderState,
		SubmitNodeCollector submitNodeCollector,
		boolean renderOutline,
		CallbackInfo ci
	) {
		RenderStatePool.stageBlockEntities(levelRenderState.blockEntityRenderStates);
	}
}
