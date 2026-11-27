package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiFeatures;
import com.ephemera.render.gui.GuiLayerIndex;
import com.ephemera.render.gui.GuiRenderStateAccess;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.List;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.client.renderer.state.gui.ScreenArea;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces the cancellable {@code @Inject(HEAD)} on {@code hasIntersection} with {@code @WrapOperation}
 * at its 4 call sites inside {@code navigateToAboveHighestElementWithIntersectingBounds} (zero
 * {@code CallbackInfoReturnable} allocation when {@code layerIndexing} is enabled), and exposes stratum
 * metadata for retained static-frame GUI replay.
 */
@Mixin(GuiRenderState.class)
abstract class GuiRenderStateMixin implements GuiRenderStateAccess {
	@Shadow @Final private List<?> strata;
	@Shadow private int firstStratumAfterBlur;

	@Unique private final GuiLayerIndex ephemera$layerIndex = new GuiLayerIndex();

	@WrapOperation(
		method = "navigateToAboveHighestElementWithIntersectingBounds",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/state/gui/GuiRenderState;hasIntersection(Lnet/minecraft/client/gui/navigation/ScreenRectangle;Ljava/util/List;)Z"
		),
		require = 4
	)
	private boolean ephemera$indexedIntersection(
		GuiRenderState instance,
		ScreenRectangle bounds,
		List<? extends ScreenArea> areas,
		Operation<Boolean> original
	) {
		if (GuiFeatures.get().layerIndexing) {
			return ephemera$layerIndex.intersects(bounds, areas);
		}
		return original.call(instance, bounds, areas);
	}

	@Inject(method = "reset", at = @At("HEAD"))
	private void ephemera$resetLayerIndex(CallbackInfo ci) {
		ephemera$layerIndex.clear();
	}

	@Override
	public List<?> ephemera$strata() {
		return this.strata;
	}

	@Override
	public int ephemera$firstStratumAfterBlur() {
		return this.firstStratumAfterBlur;
	}
}
