package com.ephemera.mixin.client.engine;

import com.ephemera.render.engine.DrawRun;
import com.ephemera.render.instancing.InstancedGpu;
import com.ephemera.render.instancing.ModelInstancing;
import java.util.List;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Draws a group's GPU-instanced model batches (26.2 signature): before the CPU draws of a strictly
 * ordered group, after them otherwise. Fences the cycle's instance upload when execution finishes.
 */
@Mixin(RenderTypeFeatureRenderer.class)
abstract class RenderTypeFeatureRendererInstancingMixin {
	@Unique private static final boolean EPHEMERA$DRAW_HOOK = ModelInstancing.markDrawHookPresent();
	@Shadow @Final private List<RenderTypeFeatureRenderer.Group> groups;

	@Inject(method = "executeGroup", at = @At("HEAD"))
	private void ephemera$drawInstancedModelsFirst(FeatureFrameContext context, int groupIndex, List<?> submits,
			boolean strictlyOrdered, CallbackInfo ci) {
		ephemera$drawInstancedModels(groupIndex, true);
	}

	@Inject(method = "executeGroup", at = @At("TAIL"))
	private void ephemera$drawInstancedModelsLast(FeatureFrameContext context, int groupIndex, List<?> submits,
			boolean strictlyOrdered, CallbackInfo ci) {
		ephemera$drawInstancedModels(groupIndex, false);
	}

	@Unique
	private void ephemera$drawInstancedModels(int groupIndex, boolean first) {
		DrawRun.end();
		if (!((Object) this instanceof ModelInstancing.CycleHolder cycles)) {
			return;
		}
		Object group = this.groups.get(groupIndex);
		if (group instanceof ModelInstancing.PlanHolder holder) {
			ModelInstancing.Plan plan = holder.ephemera$instancingPlan();
			if (!plan.isEmpty() && plan.drawsFirst() == first) {
				InstancedGpu.drawModels(cycles.ephemera$instancingCycle(), plan);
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
