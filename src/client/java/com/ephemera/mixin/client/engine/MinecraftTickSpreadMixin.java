package com.ephemera.mixin.client.engine;

import com.ephemera.engine.client.TickSpreader;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Hands the parts of a client tick that can wait a frame to {@link TickSpreader}. */
@Mixin(Minecraft.class)
abstract class MinecraftTickSpreadMixin {
	@Shadow public @Nullable ClientLevel level;

	@WrapOperation(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/texture/TextureManager;tick()V"))
	private void ephemera$textures(TextureManager textures, Operation<Void> original) {
		TickSpreader.textures(() -> original.call(textures));
	}

	@Inject(method = "tick", at = @At("HEAD"))
	private void ephemera$beforeTick(CallbackInfo ci) {
		TickSpreader.beforeTick(this.level);
	}

	@Inject(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/sounds/SoundManager;updateSource(Lnet/minecraft/client/Camera;)V"))
	private void ephemera$frame(boolean advanceGameTime, CallbackInfo ci) {
		ProfilerFiller profiler = Profiler.get();
		profiler.push("spreadTick");
		TickSpreader.frame(System.nanoTime(), this.level);
		profiler.pop();
	}

	/** Ambient sounds of the last tick must start before the pause that silences them. */
	@Inject(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/sounds/SoundManager;pauseAllExcept([Lnet/minecraft/sounds/SoundSource;)V"))
	private void ephemera$beforePause(boolean advanceGameTime, CallbackInfo ci) {
		TickSpreader.finish(this.level);
	}

	@WrapOperation(method = "tick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/multiplayer/ClientLevel;animateTick(III)V"))
	private void ephemera$ambience(ClientLevel level, int x, int y, int z, Operation<Void> original) {
		TickSpreader.ambience(() -> original.call(level, x, y, z));
	}

	@WrapOperation(method = "tick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/particle/ParticleEngine;tick()V"))
	private void ephemera$particles(ParticleEngine particles, Operation<Void> original) {
		TickSpreader.particles(() -> original.call(particles));
	}
}
