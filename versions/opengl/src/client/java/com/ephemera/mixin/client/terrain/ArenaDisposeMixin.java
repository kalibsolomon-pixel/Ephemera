package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.SectionArena;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Leaving a world gives the memory back at once instead of when the next one is drawn. */
@Mixin(SectionRenderDispatcher.class)
abstract class ArenaDisposeMixin {
	@Inject(method = "dispose", at = @At("RETURN"))
	private void ephemera$release(CallbackInfo ci) {
		SectionArena.releaseFreed();
	}
}
