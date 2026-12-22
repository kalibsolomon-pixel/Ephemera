package com.ephemera.mixin.client.engine;

import com.ephemera.render.engine.DrawRun;
import java.util.List;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** One render pass per run of draws, see {@link DrawRun}. */
@Mixin(RenderTypeFeatureRenderer.class)
abstract class DrawRunMixin {
	@Redirect(method = "executeGroup", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/rendertype/PreparedRenderType;drawFromBuffer(Lnet/minecraft/client/renderer/StagedVertexBuffer$ExecuteInfo;)V"))
	private void ephemera$drawInRun(PreparedRenderType type, StagedVertexBuffer.ExecuteInfo info) {
		DrawRun.draw(type, info);
	}

	/** A failure between two draws must not leave the pass open. */
	@Redirect(method = "executeGroup", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/StagedVertexBuffer;getExecuteInfo(Lnet/minecraft/client/renderer/StagedVertexBuffer$Draw;)Lnet/minecraft/client/renderer/StagedVertexBuffer$ExecuteInfo;"))
	private StagedVertexBuffer.ExecuteInfo ephemera$infoInRun(StagedVertexBuffer buffer, StagedVertexBuffer.Draw draw) {
		boolean found = false;
		try {
			StagedVertexBuffer.ExecuteInfo info = buffer.getExecuteInfo(draw);
			found = true;
			return info;
		} finally {
			if (!found) DrawRun.end();
		}
	}

	@Inject(method = "executeGroup", at = @At("RETURN"))
	private void ephemera$endRun(FeatureFrameContext context, int groupIndex, List<?> submits,
			boolean strictlyOrdered, CallbackInfo ci) {
		DrawRun.end();
	}
}
