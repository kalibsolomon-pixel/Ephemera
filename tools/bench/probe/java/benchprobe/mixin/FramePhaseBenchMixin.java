package benchprobe.mixin;

import benchprobe.BenchProbeClient;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public final class FramePhaseBenchMixin {
	@Inject(method = "run", at = {
		@At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;pollEvents()V"),
		@At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderSystem;pollEvents(Lcom/mojang/blaze3d/platform/SDLEventHandler;)V")
	}, require = 0)
	private void ephemeraBench$poll(CallbackInfo ci) {
		BenchProbeClient.markFramePhase(0);
	}

	@Inject(method = "run", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;runTick(Z)V"), require = 0)
	private void ephemeraBench$beforeTick(CallbackInfo ci) {
		BenchProbeClient.markFramePhase(1);
	}

	@Inject(method = "runTick", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/DeltaTracker$Timer;advanceGameTime(J)I"), require = 0)
	private void ephemeraBench$clock(CallbackInfo ci) {
		BenchProbeClient.markFramePhase(2);
	}

	@Inject(method = "runTick", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
		target = "Lnet/minecraft/client/sounds/SoundManager;updateSource(Lnet/minecraft/client/Camera;)V"), require = 0)
	private void ephemeraBench$soundEnd(CallbackInfo ci) {
		BenchProbeClient.markFramePhase(3);
	}

	@Inject(method = "renderFrame", at = {
		@At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/GpuSurface;acquireNextTexture()V"),
		@At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/device/GpuSurface;acquireNextTexture()V")
	}, require = 0)
	private void ephemeraBench$acquire(CallbackInfo ci) {
		BenchProbeClient.markFramePhase(4);
	}

	@Inject(method = "renderFrame", at = {
		@At(value = "INVOKE", shift = At.Shift.AFTER, target = "Lcom/mojang/blaze3d/systems/GpuSurface;acquireNextTexture()V"),
		@At(value = "INVOKE", shift = At.Shift.AFTER, target = "Lcom/mojang/renderpearl/api/device/GpuSurface;acquireNextTexture()V")
	}, require = 0)
	private void ephemeraBench$acquireEnd(CallbackInfo ci) {
		BenchProbeClient.markFramePhase(5);
	}

	// Insert the start timestamps after ordinary pre-call hooks, including
	// Ephemera's CPU pacing waits. Keep the end timestamps ahead of post-call work.
	@Inject(method = "renderFrame", order = 1100, at = {
		@At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/CommandEncoder;submit()V"),
		@At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;submit()V")
	}, require = 0)
	private void ephemeraBench$submit(CallbackInfo ci) {
		BenchProbeClient.markFrameTail(0);
	}

	@Inject(method = "renderFrame", at = {
		@At(value = "INVOKE", shift = At.Shift.AFTER, target = "Lcom/mojang/blaze3d/systems/CommandEncoder;submit()V"),
		@At(value = "INVOKE", shift = At.Shift.AFTER, target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;submit()V")
	}, require = 0)
	private void ephemeraBench$submitted(CallbackInfo ci) {
		BenchProbeClient.markFrameTail(1);
	}

	@Inject(method = "renderFrame", order = 1100, at = {
		@At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/GpuSurface;present()V"),
		@At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/device/GpuSurface;present()V")
	}, require = 0)
	private void ephemeraBench$present(CallbackInfo ci) {
		BenchProbeClient.markFrameTail(2);
	}

	@Inject(method = "renderFrame", at = {
		@At(value = "INVOKE", shift = At.Shift.AFTER, target = "Lcom/mojang/blaze3d/systems/GpuSurface;present()V"),
		@At(value = "INVOKE", shift = At.Shift.AFTER, target = "Lcom/mojang/renderpearl/api/device/GpuSurface;present()V")
	}, require = 0)
	private void ephemeraBench$presented(CallbackInfo ci) {
		BenchProbeClient.markFrameTail(3);
	}
}
