package com.ephemera.mixin.client.engine;

import com.ephemera.render.instancing.StillModels;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderState.class)
abstract class LevelRenderStateStillMixin implements StillModels.FrameHolder {
	@Unique private final StillModels.Frame ephemera$stillModels = new StillModels.Frame();

	@Override
	public StillModels.Frame ephemera$stillModels() {
		return ephemera$stillModels;
	}

	@Inject(method = "reset", at = @At("HEAD"))
	private void ephemera$resetStill(CallbackInfo ci) {
		ephemera$stillModels.clear();
	}
}
