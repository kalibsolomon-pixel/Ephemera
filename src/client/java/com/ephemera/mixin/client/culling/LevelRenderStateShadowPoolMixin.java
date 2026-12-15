package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.ShadowPiecesListPool;
import java.util.List;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Recycles pooled {@link EntityRenderState#shadowPieces} lists back to {@link ShadowPiecesListPool}
 * when {@link LevelRenderState#reset()} discards the frame's extracted entity states.
 */
@Mixin(LevelRenderState.class)
abstract class LevelRenderStateShadowPoolMixin {
	@Shadow @Final public List<EntityRenderState> entityRenderStates;

	@Inject(method = "reset", at = @At("HEAD"))
	private void ephemera$recycleShadowLists(CallbackInfo ci) {
		if (!ShadowPiecesListPool.isRenderThread()) {
			return;
		}
		ShadowPiecesListPool.releaseStaged();
		List<EntityRenderState> states = this.entityRenderStates;
		int n = states.size();
		for (int i = 0; i < n; i++) {
			if (states.get(i) instanceof ShadowPiecesListPool.Releasable releasable) {
				releasable.ephemera$releaseShadowPieces();
			}
		}
	}
}
