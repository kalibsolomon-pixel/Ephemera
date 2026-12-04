package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.OriginTextHitTest;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.function.Consumer;
import net.minecraft.client.renderer.state.gui.GuiTextRenderState;
import net.minecraft.network.chat.Style;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Hover tooltips/cursors ({@code GuiGraphicsExtractor$RenderingTextCollector}) and click lookups
 * ({@code ActiveTextCollector$ClickableStyleFinder}) hit-test text through
 * {@code findElementUnderCursor}; for text {@link GuiTextRenderStateCacheMixin} prepared at origin,
 * {@link OriginTextHitTest} applies the offset that the vanilla test cannot see.
 */
@Mixin(targets = {
	"net.minecraft.client.gui.GuiGraphicsExtractor$RenderingTextCollector",
	"net.minecraft.client.gui.ActiveTextCollector$ClickableStyleFinder"
})
abstract class OriginTextHitTestMixin {
	@WrapOperation(
		method = "accept(Lnet/minecraft/client/gui/TextAlignment;IILnet/minecraft/client/gui/ActiveTextCollector$Parameters;Lnet/minecraft/util/FormattedCharSequence;)V",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/gui/ActiveTextCollector;findElementUnderCursor(Lnet/minecraft/client/renderer/state/gui/GuiTextRenderState;FFLjava/util/function/Consumer;)V"
		)
	)
	private void ephemera$hitTestOriginText(
		GuiTextRenderState text, float testX, float testY, Consumer<Style> output, Operation<Void> original
	) {
		if (!OriginTextHitTest.find(text, testX, testY, output)) {
			original.call(text, testX, testY, output);
		}
	}
}
