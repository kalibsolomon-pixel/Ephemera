package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiDrawCache;
import com.ephemera.render.gui.GuiElementOrder;
import com.ephemera.render.gui.GuiFeatures;
import com.ephemera.render.gui.GuiItemBatchAccess;
import com.ephemera.render.gui.GuiItemBlitCache;
import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.GuiItemAtlas;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import org.joml.Matrix3x2fc;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.Set;
import java.util.function.Consumer;

@Mixin(GuiRenderer.class)
abstract class GuiRendererMixin {
	@Unique private final GuiItemBlitCache ephemera$itemBlits = new GuiItemBlitCache();
	@Unique private final GuiDrawCache ephemera$guiDraws = new GuiDrawCache();
	@Unique private long ephemera$guiRenderStartNs;

	@Inject(method = "render", at = @At("HEAD"))
	private void ephemera$beginGuiRenderDiag(CallbackInfo ci) {
		ephemera$guiRenderStartNs = FrameStallDiagnostics.isEnabled() ? System.nanoTime() : 0L;
	}

	@Inject(method = "render", at = @At("RETURN"))
	private void ephemera$endGuiRenderDiag(CallbackInfo ci) {
		long start = ephemera$guiRenderStartNs;
		ephemera$guiRenderStartNs = 0L;
		if (start != 0L) {
			FrameStallDiagnostics.addGuiNs(System.nanoTime() - start);
		}
	}

	@Redirect(
		method = "clearUnusedOversizedItemRenderers",
		at = @At(value = "INVOKE", target = "Ljava/util/Set;iterator()Ljava/util/Iterator;")
	)
	@SuppressWarnings({"rawtypes", "unchecked"})
	private Iterator ephemera$skipEmptyOversizedIterator(Set entries) {
		return entries.isEmpty() ? Collections.emptyIterator() : entries.iterator();
	}

	@WrapOperation(method = "prepareItemElements", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/state/gui/GuiRenderState;forEachItem(Ljava/util/function/Consumer;)V",
		ordinal = 0))
	private void ephemera$batchItems(GuiRenderState state, Consumer<?> action, Operation<Void> original,
			@Local GuiItemAtlas atlas) {
		if (!(atlas instanceof GuiItemBatchAccess batch)) {
			original.call(state, action);
			return;
		}
		batch.ephemera$beginItems();
		if (GuiFeatures.get().itemStateCache) ephemera$itemBlits.begin();
		try {
			original.call(state, action);
		} finally {
			ephemera$itemBlits.end();
			batch.ephemera$endItems();
		}
	}

	@Redirect(method = "submitBlitFromItemAtlas",
		at = @At(value = "NEW", target = "net/minecraft/client/renderer/state/gui/BlitRenderState"), require = 0)
	private BlitRenderState ephemera$reuseItemBlit(@Coerce Object pipeline, TextureSetup texture,
			Matrix3x2fc pose, int x0, int y0, int x1, int y1, float u0, float u1, float v0, float v1,
			int color, ScreenRectangle clip, ScreenRectangle bounds) {
		return ephemera$itemBlits.create(pipeline, texture, pose, x0, y0, x1, y1, u0, u1, v0, v1, color, clip, bounds);
	}

	@Inject(method = "prepare", at = @At("HEAD"))
	private void ephemera$beginGuiDraws(CallbackInfo ci) {
		ephemera$guiDraws.begin();
	}

	@Inject(method = "prepare", at = @At("RETURN"))
	private void ephemera$endGuiDraws(CallbackInfo ci) {
		ephemera$guiDraws.end();
	}

	@Redirect(
		method = "addElementToMesh",
		at = @At(value = "NEW", target = "net/minecraft/client/gui/render/GuiRenderer$Draw"),
		require = 0
	)
	private GuiRenderer.Draw ephemera$reuseGuiDraw(
		StagedVertexBuffer.Draw draw,
		@Coerce Object pipeline,
		TextureSetup texture,
		ScreenRectangle scissor
	) {
		return ephemera$guiDraws.create(draw, pipeline, texture, scissor);
	}

	@ModifyArg(
		method = "prepare",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/state/gui/GuiRenderState;sortElements(Ljava/util/Comparator;)V"),
		index = 0
	)
	private Comparator<GuiElementRenderState> ephemera$unboxedElementOrder(Comparator<GuiElementRenderState> vanilla) {
		return GuiFeatures.get().skipTextSortWork ? GuiElementOrder.INSTANCE : vanilla;
	}

	@Inject(method = "close", at = @At("HEAD"))
	private void ephemera$clearCachesOnClose(CallbackInfo ci) {
		ephemera$guiDraws.clear();
		ephemera$itemBlits.clear();
	}
}
