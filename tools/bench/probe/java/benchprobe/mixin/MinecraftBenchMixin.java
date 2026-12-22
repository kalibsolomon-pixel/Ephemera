package benchprobe.mixin;

import benchprobe.BenchProbeClient;
import benchprobe.SectionProfile;
import net.minecraft.client.Minecraft;
import net.minecraft.util.profiling.ProfilerFiller;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Minecraft.class)
public final class MinecraftBenchMixin {
	@Inject(method = "renderFrame", at = @At("TAIL"))
	private void ephemeraBench$onFrameComplete(CallbackInfo ci) {
		BenchProbeClient.onFrameComplete();
	}

	@Inject(method = "constructProfiler", at = @At("HEAD"), cancellable = true)
	private void ephemeraBench$sections(CallbackInfoReturnable<ProfilerFiller> cir) {
		if (SectionProfile.ENABLED) cir.setReturnValue(SectionProfile.begin());
	}

	@Inject(method = "getTickTargetMillis", at = @At("HEAD"), cancellable = true)
	private void ephemeraBench$tickRate(float vanilla, CallbackInfoReturnable<Float> cir) {
		float ms = BenchProbeClient.tickMillis();
		if (ms > 0f) cir.setReturnValue(ms);
	}

	@Inject(method = "runTick", at = @At("RETURN"))
	private void ephemeraBench$onFrameEnd(CallbackInfo ci) {
		SectionProfile.end();
	}

	@Inject(method = "tick", at = @At("TAIL"))
	private void ephemeraBench$onTick(CallbackInfo ci) {
		BenchProbeClient.onClientTick();
	}
}
