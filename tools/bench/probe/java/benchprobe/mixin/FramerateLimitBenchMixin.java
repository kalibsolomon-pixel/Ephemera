package benchprobe.mixin;

import com.mojang.blaze3d.platform.FramerateLimitTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Some mods read 260 as a real limit, while Minecraft reads it as unlimited. */
@Mixin(value = FramerateLimitTracker.class, priority = 5000)
public final class FramerateLimitBenchMixin {
	private static final boolean UNLIMITED = Boolean.getBoolean("ephemera.bench.forceUnlimited");

	@Inject(method = "getFramerateLimit", at = @At("RETURN"), cancellable = true)
	private void ephemeraBench$unlimited(CallbackInfoReturnable<Integer> cir) {
		if (UNLIMITED) cir.setReturnValue(1_000_000);
	}
}
