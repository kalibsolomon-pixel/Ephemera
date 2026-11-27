package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.StagedDrawSlicePool;
import java.util.List;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Releases any still-pooled slice lists (such as empty or un-uploaded draws that did not run
 * {@code freeVertexData()}) when {@link StagedVertexBuffer#endDraw()} clears the draw list.
 */
@Mixin(StagedVertexBuffer.class)
abstract class StagedVertexBufferEndDrawMixin {
	@Shadow @Final private List<?> draws;

	@Inject(method = "endDraw", at = @At("HEAD"))
	private void ephemera$releaseEmptyDrawLists(CallbackInfo ci) {
		for (int i = 0, n = draws.size(); i < n; i++) {
			if (draws.get(i) instanceof StagedDrawSlicePool.ReleasableDraw draw) {
				draw.ephemera$releaseSliceList();
			}
		}
	}
}
