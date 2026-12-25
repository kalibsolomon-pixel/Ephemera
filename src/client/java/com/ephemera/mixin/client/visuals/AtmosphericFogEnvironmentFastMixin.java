package com.ephemera.mixin.client.visuals;

import java.lang.reflect.Method;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.fog.environment.AtmosphericFogEnvironment;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;

/**
 * Skips redundant per-frame biome and sky-light lookups in
 * {@link AtmosphericFogEnvironment#updateRainFogState} whenever {@code level.getRainLevel() == 0},
 * where vanilla multiplies both lookup results by {@code 0.0f}.
 *
 * <p>Preserves exact floating-point decay of {@code rainFogMultiplier} toward {@code 0.0f} after
 * rain stops while avoiding thousands of per-second {@code ClientChunkCache.getChunk} and
 * {@code LightEngine.getLightValue} calls (including render-thread lock contention with mods such
 * as Bobby that synchronize fake light section maps). Automatically stands down if another mod
 * mixes into {@code AtmosphericFogEnvironment}.
 */
@Mixin(AtmosphericFogEnvironment.class)
abstract class AtmosphericFogEnvironmentFastMixin {
	@Shadow private float rainFogMultiplier;
	@Unique private static byte ephemera$cleanTargetState; // 0 = unchecked, 1 = clean, -1 = foreign mixin present

	@Unique
	private static boolean ephemera$checkCleanTarget() {
		try {
			for (Method m : AtmosphericFogEnvironment.class.getDeclaredMethods()) {
				MixinMerged merged = m.getAnnotation(MixinMerged.class);
				if (merged != null) {
					String mixin = merged.mixin();
					if (mixin == null || !mixin.startsWith("com.ephemera.")) {
						return false;
					}
				}
			}
			return true;
		} catch (Throwable ignored) {
			return false;
		}
	}

	@Inject(method = "updateRainFogState", at = @At("HEAD"), cancellable = true)
	private void ephemera$skipDryRainFogLookups(Camera camera, ClientLevel level, DeltaTracker deltaTracker, CallbackInfo ci) {
		byte state = ephemera$cleanTargetState;
		if (state == 0) {
			state = ephemera$checkCleanTarget() ? (byte) 1 : (byte) -1;
			ephemera$cleanTargetState = state;
		}
		if (state < 0) {
			return;
		}
		if (level.getRainLevel(deltaTracker.getGameTimeDeltaPartialTick(false)) == 0.0f) {
			if (this.rainFogMultiplier != 0.0f) {
				this.rainFogMultiplier += (0.0f - this.rainFogMultiplier) * deltaTracker.getGameTimeDeltaTicks() * 0.2f;
			}
			ci.cancel();
		}
	}
}
