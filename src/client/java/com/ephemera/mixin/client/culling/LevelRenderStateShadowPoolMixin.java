package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.RenderStatePool;
import com.ephemera.render.culling.ShadowPiecesListPool;
import java.util.List;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Recycles pooled {@link EntityRenderState}s, {@link BlockEntityRenderState}s, and
 * {@link EntityRenderState#shadowPieces} lists when {@link LevelRenderState#reset()} discards the
 * previous frame's extracted states.
 */
@Mixin(LevelRenderState.class)
abstract class LevelRenderStateShadowPoolMixin {
	@Shadow @Final public List<EntityRenderState> entityRenderStates;
	@Shadow @Final public List<BlockEntityRenderState> blockEntityRenderStates;

	@Inject(method = "reset", at = @At("HEAD"))
	private void ephemera$recycleShadowLists(CallbackInfo ci) {
		if (!ShadowPiecesListPool.isRenderThread()) {
			return;
		}
		RenderStatePool.endAllExtract();
		RenderStatePool.releaseStaged();
		ShadowPiecesListPool.releaseStaged();
		List<EntityRenderState> states = this.entityRenderStates;
		int n = states.size();
		if (n > 0) {
			RenderStatePool.stageEntities(states);
			RenderStatePool.releaseStaged();
			ShadowPiecesListPool.releaseStaged();
		}
		List<BlockEntityRenderState> beStates = this.blockEntityRenderStates;
		if (!beStates.isEmpty()) {
			RenderStatePool.stageBlockEntities(beStates);
			RenderStatePool.releaseStaged();
		}
	}
}
