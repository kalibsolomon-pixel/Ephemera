package benchprobe.mixin;

import benchprobe.BenchProbeClient;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MouseHandler.class)
public final class MouseHandlerBenchMixin {
	// The call site can move when a mod samples buffered input after surface acquisition.
	@Inject(method = "handleAccumulatedMovement", at = @At("HEAD"))
	private void ephemeraBench$onMouseSample(CallbackInfo ci) {
		BenchProbeClient.onMouseSample();
	}

	@Inject(method = "handleAccumulatedMovement", at = @At("RETURN"), require = 0)
	private void ephemeraBench$onMouseEnd(CallbackInfo ci) {
		BenchProbeClient.markFramePhase(6);
	}
}
