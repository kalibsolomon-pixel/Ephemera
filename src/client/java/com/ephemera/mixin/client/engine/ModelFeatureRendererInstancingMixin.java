package com.ephemera.mixin.client.engine;

import com.ephemera.render.instancing.ModelInstancing;
import com.ephemera.render.instancing.StillModels;
import java.util.List;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * GPU-instanced entity and block-entity models (see {@link ModelInstancing}).
 *
 * <p>{@code buildGroup} preflights the group, and {@code prepareModel} either captures the submit
 * right after its single {@code setupAnim} or leaves it to vanilla. The instanced batches are drawn
 * by the version's {@code RenderTypeFeatureRendererInstancingMixin} at the end of the group.
 */
@Mixin(ModelFeatureRenderer.class)
abstract class ModelFeatureRendererInstancingMixin implements ModelInstancing.CycleHolder {
	@Unique private final ModelInstancing.Cycle ephemera$instancingCycle = new ModelInstancing.Cycle();

	@Override
	public ModelInstancing.Cycle ephemera$instancingCycle() {
		return ephemera$instancingCycle;
	}

	@Inject(method = "buildGroup", at = @At("HEAD"))
	private void ephemera$beginInstancedGroup(FeatureFrameContext context, List<ModelFeatureRenderer.Submit<?>> submits,
			CallbackInfo ci) {
		Object group = ((RenderTypeFeatureRendererAccess) this).ephemera$currentGroup();
		if (group instanceof ModelInstancing.PlanHolder holder) {
			ModelInstancing.beginGroup(ephemera$instancingCycle, holder.ephemera$instancingPlan(), holder.ephemera$canReorder(), submits);
		} else {
			ModelInstancing.endGroup();
		}
	}

	@Inject(method = "buildGroup", at = @At("RETURN"))
	private void ephemera$endInstancedGroup(FeatureFrameContext context, List<ModelFeatureRenderer.Submit<?>> submits,
			CallbackInfo ci) {
		ModelInstancing.endGroup();
	}

	@Shadow
	private <S> void prepareModel(ModelFeatureRenderer.Submit<S> submit) {}

	@Inject(method = "prepareModel", at = @At("HEAD"), cancellable = true)
	private void ephemera$instanceModel(ModelFeatureRenderer.Submit<?> submit, CallbackInfo ci) {
		if (submit.state() instanceof StillModels.Many many) {
			if (!ModelInstancing.tryInstance(many)) {
				for (int i = 0; i < many.size(); i++) prepareModel(many.submit(i));
			}
			ci.cancel();
		} else if (ModelInstancing.tryInstance(submit)) {
			ci.cancel();
		}
	}
}
