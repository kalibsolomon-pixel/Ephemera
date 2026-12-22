package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.HudDraw;
import com.ephemera.render.gui.HudPacer;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.util.List;
import java.util.Map;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Keeps the draws of a HUD layout for the frames that reuse it (see {@link HudPacer}). The vertex
 * buffers move on to their next slot when the layout is dropped, instead of after every frame.
 */
@Mixin(GuiRenderer.class)
abstract class GuiRendererHudPaceMixin {
	@Shadow @Final GuiRenderState renderState;
	@Shadow @Final private List<Object> draws;
	@Shadow @Final private Map<VertexFormat, MappableRingBuffer> vertexBuffers;
	@Shadow @Final private Map<Object, ?> oversizedItemRenderers;
	@Shadow private int firstDrawIndexAfterBlur;

	/** The draws are held for later frames. Set before drawing, so a failed draw leaves nothing behind. */
	@Unique private boolean ephemera$held;
	@Unique private boolean ephemera$foreign;

	@WrapOperation(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/render/GuiRenderer;prepare()V"))
	private void ephemera$reuseLayout(GuiRenderer self, Operation<Void> original) {
		if (HudPacer.reusing()) {
			if (this.ephemera$usable()) {
				this.ephemera$lookForOthers();
				return;
			}
			HudPacer.layOutLate();
		}
		if (this.ephemera$held) {
			this.ephemera$held = false;
			for (MappableRingBuffer buffer : this.vertexBuffers.values()) buffer.rotate();
			this.draws.clear();
			this.firstDrawIndexAfterBlur = Integer.MAX_VALUE;
		}
		boolean keep = HudPacer.wantsKeep() && this.oversizedItemRenderers.isEmpty();
		original.call(self);
		this.ephemera$held = keep && this.oversizedItemRenderers.isEmpty() && !this.draws.isEmpty();
		HudPacer.keep(this.ephemera$held ? this::ephemera$usable : null);
	}

	@Unique
	private boolean ephemera$usable() {
		for (Object draw : this.draws) {
			if (!((HudDraw) draw).ephemera$usable()) return false;
		}
		return this.ephemera$held;
	}

	@Unique
	private void ephemera$lookForOthers() {
		this.ephemera$foreign = false;
		this.renderState.forEachElement(element -> this.ephemera$foreign = true, GuiRenderState.TraverseRange.ALL);
		this.renderState.forEachText(text -> this.ephemera$foreign = true);
		this.renderState.forEachItem(item -> this.ephemera$foreign = true);
		this.renderState.forEachPictureInPicture(picture -> this.ephemera$foreign = true);
		if (this.ephemera$foreign) HudPacer.foreignElements();
	}

	@WrapOperation(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/MappableRingBuffer;rotate()V"))
	private void ephemera$keepVertices(MappableRingBuffer buffer, Operation<Void> original) {
		if (!this.ephemera$held) original.call(buffer);
	}

	@WrapOperation(method = "render", at = @At(value = "INVOKE", target = "Ljava/util/List;clear()V"))
	private void ephemera$keepDraws(List<?> list, Operation<Void> original) {
		if (!this.ephemera$held || list != this.draws) original.call(list);
	}

	@WrapOperation(method = "render", at = @At(value = "FIELD", opcode = 181 /* PUTFIELD */,
		target = "Lnet/minecraft/client/gui/render/GuiRenderer;firstDrawIndexAfterBlur:I"))
	private void ephemera$keepBlurSplit(GuiRenderer self, int value, Operation<Void> original) {
		if (!this.ephemera$held) original.call(self, value);
	}

	@Inject(method = "render", at = @At("RETURN"))
	private void ephemera$endFrame(CallbackInfo ci) {
		HudPacer.endFrame();
	}
}
