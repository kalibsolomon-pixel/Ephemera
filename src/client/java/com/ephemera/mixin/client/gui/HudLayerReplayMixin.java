package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.HudLayerReplay;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
import net.minecraft.client.gui.components.ChatComponent;
import net.minecraft.world.scores.Objective;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Replays the sidebar and chat between ticks. Both calls sit directly after {@code nextStratum()}.
 * Wrapping the call keeps other mods' hooks inside the layer paired: they all run or all wait.
 */
@Mixin(Hud.class)
abstract class HudLayerReplayMixin {
	@WrapOperation(
		method = "extractScoreboardSidebar",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/Hud;displayScoreboardSidebar(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/world/scores/Objective;)V")
	)
	private void ephemera$replaySidebar(Hud self, GuiGraphicsExtractor graphics, Objective objective, Operation<Void> original) {
		if (HudLayerReplay.SIDEBAR.replay(graphics, objective)) return;
		boolean ok = false;
		try {
			original.call(self, graphics, objective);
			ok = true;
		} finally {
			if (ok) HudLayerReplay.SIDEBAR.record(graphics);
			else HudLayerReplay.SIDEBAR.abort();
		}
	}

	@WrapOperation(
		method = "extractChat",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/components/ChatComponent;extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;Lnet/minecraft/client/gui/Font;IIILnet/minecraft/client/gui/components/ChatComponent$DisplayMode;Z)V")
	)
	private void ephemera$replayChat(ChatComponent chat, GuiGraphicsExtractor graphics, Font font, int ticks,
			int mouseX, int mouseY, ChatComponent.DisplayMode mode, boolean changeCursor, Operation<Void> original) {
		if (changeCursor) {
			HudLayerReplay.CHAT.invalidate();
			original.call(chat, graphics, font, ticks, mouseX, mouseY, mode, changeCursor);
			return;
		}
		if (HudLayerReplay.CHAT.replay(graphics, chat, mode, 0)) return;
		boolean ok = false;
		try {
			original.call(chat, graphics, font, ticks, mouseX, mouseY, mode, changeCursor);
			ok = true;
		} finally {
			if (ok) HudLayerReplay.CHAT.record(graphics);
			else HudLayerReplay.CHAT.abort();
		}
	}
}
