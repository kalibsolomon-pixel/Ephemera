package com.ephemera.mixin.client.gui;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.gui.RedrawPacer;
import com.ephemera.render.gui.PacedItem;
import com.ephemera.visuals.PerformanceRecorder;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import net.minecraft.client.gui.render.GuiRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The game draws the icon of every enchanted item anew in every frame, each with a clear and two draws of
 * its own. Here they take turns, so each moves {@code guiGlintFps} times a second.
 */
@Mixin(GuiRenderer.class)
abstract class GuiItemPaceMixin {
	@Shadow private int frameNumber;
	@Unique private final RedrawPacer ephemera$pacer = new RedrawPacer();
	@Unique private boolean ephemera$paced;

	@Inject(method = "prepareItemElements", at = @At("HEAD"))
	private void ephemera$beginItems(CallbackInfo ci) {
		PerformanceRecorder.enter("items");
		var config = EphemeraCommon.config();
		this.ephemera$paced = config.guiGlintRateLimit;
		if (this.ephemera$paced) this.ephemera$pacer.frame(System.nanoTime(), 1_000_000_000L / Math.clamp(config.guiGlintFps, 1, 1000));
	}

	@Inject(method = "prepareItemElements", at = @At("RETURN"))
	private void ephemera$endItems(CallbackInfo ci) {
		PerformanceRecorder.exit();
	}

	/** The frame an icon was drawn on, compared with this one. Reached for moving icons only. */
	@WrapOperation(method = "method_71055", at = @At(value = "FIELD", opcode = 180 /* GETFIELD */,
		target = "Lnet/minecraft/client/gui/render/GuiRenderer$AtlasPosition;lastAnimatedOnFrame:I"))
	private int ephemera$takeTurns(@Coerce Object position, Operation<Integer> original) {
		int drawnOn = original.call(position);
		if (!this.ephemera$paced || drawnOn == this.frameNumber) return drawnOn;
		PacedItem item = (PacedItem) position;
		if (!this.ephemera$pacer.due(item.ephemera$drawn())) return this.frameNumber;
		item.ephemera$drawn(this.ephemera$pacer.time());
		return drawnOn;
	}

	@Inject(method = "draw", at = @At("HEAD"))
	private void ephemera$beginDraw(GpuBufferSlice fog, CallbackInfo ci) {
		PerformanceRecorder.enter("draw");
	}

	@Inject(method = "draw", at = @At("RETURN"))
	private void ephemera$endDraw(GpuBufferSlice fog, CallbackInfo ci) {
		PerformanceRecorder.exit();
	}
}
