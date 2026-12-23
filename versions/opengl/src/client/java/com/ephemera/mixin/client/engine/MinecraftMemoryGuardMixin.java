package com.ephemera.mixin.client.engine;

import com.ephemera.EphemeraCommon;
import com.ephemera.engine.StateInterning;
import com.ephemera.render.culling.EntityOcclusionManager;
import com.ephemera.render.gui.HudPacer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Trims interning tables on world unload for OpenGL-only versions. */
@Mixin(Minecraft.class)
abstract class MinecraftMemoryGuardMixin {
	@Inject(method = "clearClientLevel(Lnet/minecraft/client/gui/screens/Screen;)V", at = @At("TAIL"))
	private void ephemera$onWorldUnload(Screen screen, CallbackInfo ci) {
		HudPacer.forget();
		EntityOcclusionManager.reset(null);
		if (EphemeraCommon.config().memoryLeakGuard) {
			StateInterning.trim();
		}
	}
}
