package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.HudLayerReplay;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
import net.minecraft.client.gui.components.PlayerTabOverlay;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.Scoreboard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Replays the held tab list between ticks. It re-sorts and measures up to 80 names per extraction. */
@Mixin(Hud.class)
abstract class TabListReplayMixin {
	@WrapOperation(
		method = "extractTabList",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/components/PlayerTabOverlay;extractRenderState(Lnet/minecraft/client/gui/GuiGraphicsExtractor;ILnet/minecraft/world/scores/Scoreboard;Lnet/minecraft/world/scores/Objective;)V")
	)
	private void ephemera$replayTabList(PlayerTabOverlay tabList, GuiGraphicsExtractor graphics, int width,
			Scoreboard scoreboard, Objective objective, Operation<Void> original) {
		if (HudLayerReplay.TAB_LIST.replay(graphics, scoreboard, objective, width)) return;
		boolean ok = false;
		try {
			original.call(tabList, graphics, width, scoreboard, objective);
			ok = true;
		} finally {
			if (ok) HudLayerReplay.TAB_LIST.record(graphics);
			else HudLayerReplay.TAB_LIST.abort();
		}
	}
}
