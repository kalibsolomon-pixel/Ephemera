package com.ephemera.mixin.client.engine;

import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.world.scores.Scoreboard;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Scoreboard.class)
abstract class ClientTeamWarningMixin {
	// Only the warning is repetitive. Every team update and every callback still runs.
	@WrapOperation(method = "addPlayerTeam", require = 0,
		at = @At(value = "INVOKE", target = "Lorg/slf4j/Logger;warn(Ljava/lang/String;Ljava/lang/Object;)V"))
	private void ephemera$groupTeamWarnings(Logger logger, String message, Object team, Operation<Void> original) {
		if (RenderSystem.isOnRenderThread() && "Requested creation of existing team '{}'".equals(message)
				&& FrameStallDiagnostics.repeatedTeamWarning()) return;
		original.call(logger, message, team);
	}
}
