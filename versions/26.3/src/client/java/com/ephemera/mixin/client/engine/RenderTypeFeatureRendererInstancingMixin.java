package com.ephemera.mixin.client.engine;

import com.ephemera.render.instancing.InstancedGpu;
import com.ephemera.render.instancing.ModelInstancing;
import com.mojang.renderpearl.api.commands.RenderPass;
import java.util.List;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import net.minecraft.client.renderer.oit.OitStage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Draws a group's GPU-instanced model batches after its CPU draws, in the pass and OIT stage the
 * feature dispatcher supplies (26.3+ signature), and fences the cycle's instance upload when
 * execution finishes.
 */
@Mixin(RenderTypeFeatureRenderer.class)
abstract class RenderTypeFeatureRendererInstancingMixin {
	@Unique private static final boolean EPHEMERA$DRAW_HOOK = ModelInstancing.markDrawHookPresent();
	@Shadow @Final private List<RenderTypeFeatureRenderer.Group> groups;

	@Inject(method = "executeGroup", at = @At("TAIL"))
	private void ephemera$drawInstancedModels(FeatureFrameContext context, OitStage stage, RenderPass pass, int groupIndex,
			List<?> submits, boolean strictlyOrdered, CallbackInfo ci) {
		if (!((Object) this instanceof ModelInstancing.CycleHolder cycles)) {
			return;
		}
		Object group = this.groups.get(groupIndex);
		if (group instanceof ModelInstancing.PlanHolder holder) {
			ModelInstancing.Plan plan = holder.ephemera$instancingPlan();
			if (!plan.isEmpty()) {
				InstancedGpu.drawModels(cycles.ephemera$instancingCycle(), plan, pass, stage);
			}
		}
	}

	@Inject(method = "finishExecute", at = @At("HEAD"))
	private void ephemera$finishInstancedModels(FeatureFrameContext context, CallbackInfo ci) {
		if ((Object) this instanceof ModelInstancing.CycleHolder cycles) {
			InstancedGpu.finishModels(cycles.ephemera$instancingCycle());
		}
	}
}
