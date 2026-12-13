package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiElementOrder;
import com.ephemera.render.gui.GuiFeatures;
import com.ephemera.render.gui.GuiItemBatchAccess;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.gui.render.GuiItemAtlas;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import java.util.Comparator;
import java.util.function.Consumer;

@Mixin(GuiRenderer.class)
abstract class GuiRendererMixin {
	@WrapOperation(method = "prepareItemElements", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/state/gui/GuiRenderState;forEachItem(Ljava/util/function/Consumer;)V",
		ordinal = 0))
	private void ephemera$batchItems(GuiRenderState state, Consumer<?> action, Operation<Void> original,
			@Local GuiItemAtlas atlas) {
		if (!(atlas instanceof GuiItemBatchAccess batch) || !GuiFeatures.get().glintRateLimit) {
			original.call(state, action);
			return;
		}
		batch.ephemera$beginItems();
		try {
			original.call(state, action);
		} finally {
			batch.ephemera$endItems();
		}
	}

	@ModifyArg(
		method = "prepare",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/state/gui/GuiRenderState;sortElements(Ljava/util/Comparator;)V"),
		index = 0
	)
	private Comparator<GuiElementRenderState> ephemera$unboxedElementOrder(Comparator<GuiElementRenderState> vanilla) {
		return GuiFeatures.get().skipTextSortWork ? GuiElementOrder.INSTANCE : vanilla;
	}
}
