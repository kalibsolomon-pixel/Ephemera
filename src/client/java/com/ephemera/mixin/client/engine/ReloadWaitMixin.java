package com.ephemera.mixin.client.engine;

import com.ephemera.EphemeraCommon;
import net.minecraft.client.gui.screens.LoadingOverlay;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

/** A resource reload that is done does not have to stay on screen for a full second. */
@Mixin(LoadingOverlay.class)
abstract class ReloadWaitMixin {
	@ModifyConstant(method = "isReadyToFadeOut", constant = @Constant(longValue = 1000L))
	private long ephemera$minimumTime(long duration) {
		return EphemeraCommon.config().loadingNonBlockingReload ? 0L : duration;
	}
}
