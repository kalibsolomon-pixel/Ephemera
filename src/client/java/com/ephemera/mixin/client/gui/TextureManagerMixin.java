package com.ephemera.mixin.client.gui;

import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.render.gui.GuiItemBakingManager;
import com.ephemera.render.gui.GuiRetainedFrameInvalidator;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.renderer.texture.TextureManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(TextureManager.class)
abstract class TextureManagerMixin {
	// Render-thread-only 4-entry reference-identity cache for TextureManager.getTexture(Identifier).
	// Eliminates repeated HashMap probing for hot repeated atlases (blocks, entities, particles,
	// font, GUI) while standing down if any foreign mixin touches TextureManager.
	@Unique private static volatile Thread ephemera$renderThread;
	@Unique private static int ephemera$mruAllowedState; // 0 = unknown, 1 = allowed, -1 = blocked

	@Unique private final AtomicInteger ephemera$clearEpoch = new AtomicInteger();
	@Unique private int ephemera$seenEpoch;
	@Unique private volatile boolean ephemera$closing;
	@Unique private Object ephemera$k0;
	@Unique private Object ephemera$k1;
	@Unique private Object ephemera$k2;
	@Unique private Object ephemera$k3;
	@Unique private Object ephemera$v0;
	@Unique private Object ephemera$v1;
	@Unique private Object ephemera$v2;
	@Unique private Object ephemera$v3;
	@Unique private int ephemera$nextSlot;

	@Unique
	private static boolean ephemera$isOnRenderThread() {
		Thread cur = Thread.currentThread();
		if (cur == ephemera$renderThread) {
			return true;
		}
		if (ephemera$renderThread == null && RenderSystem.isOnRenderThread()) {
			ephemera$renderThread = cur;
			return true;
		}
		return false;
	}

	@Unique
	private static boolean ephemera$mruAllowed() {
		int state = ephemera$mruAllowedState;
		if (state != 0) {
			return state > 0;
		}
		boolean allowed = !ClientMixinIntrospection.hasForeignMixins(TextureManager.class);
		ephemera$mruAllowedState = allowed ? 1 : -1;
		return allowed;
	}

	@Unique
	private void ephemera$clearSlotsOnRenderThread(int epoch) {
		this.ephemera$seenEpoch = epoch;
		this.ephemera$k0 = null;
		this.ephemera$k1 = null;
		this.ephemera$k2 = null;
		this.ephemera$k3 = null;
		this.ephemera$v0 = null;
		this.ephemera$v1 = null;
		this.ephemera$v2 = null;
		this.ephemera$v3 = null;
		this.ephemera$nextSlot = 0;
	}

	@WrapOperation(
		method = "getTexture",
		at = @At(value = "INVOKE", target = "Ljava/util/Map;get(Ljava/lang/Object;)Ljava/lang/Object;")
	)
	private Object ephemera$lookupTextureMru(Map<?, ?> map, Object key, Operation<Object> original) {
		if (key == null || this.ephemera$closing || !ephemera$isOnRenderThread() || !ephemera$mruAllowed()) {
			return original.call(map, key);
		}
		int epoch = this.ephemera$clearEpoch.get();
		if (epoch != this.ephemera$seenEpoch) {
			ephemera$clearSlotsOnRenderThread(epoch);
		} else {
			if (key == this.ephemera$k0) return this.ephemera$v0;
			if (key == this.ephemera$k1) return this.ephemera$v1;
			if (key == this.ephemera$k2) return this.ephemera$v2;
			if (key == this.ephemera$k3) return this.ephemera$v3;
		}
		Object value = original.call(map, key);
		if (value != null && !this.ephemera$closing && this.ephemera$clearEpoch.get() == epoch) {
			switch (this.ephemera$nextSlot) {
				case 0 -> { this.ephemera$k0 = key; this.ephemera$v0 = value; }
				case 1 -> { this.ephemera$k1 = key; this.ephemera$v1 = value; }
				case 2 -> { this.ephemera$k2 = key; this.ephemera$v2 = value; }
				default -> { this.ephemera$k3 = key; this.ephemera$v3 = value; }
			}
			this.ephemera$nextSlot = (this.ephemera$nextSlot + 1) & 3;
		}
		return value;
	}

	@Inject(method = "tick", at = @At("TAIL"))
	private void ephemera$countTextureTick(CallbackInfo ci) {
		GuiItemBakingManager.onTextureTick();
	}

	@Inject(method = {"register", "release"}, at = {@At("HEAD"), @At("TAIL")})
	private void ephemera$invalidateGuiRetainedOnTextureChange(CallbackInfo ci) {
		this.ephemera$clearEpoch.incrementAndGet();
		GuiRetainedFrameInvalidator.bump();
	}

	@Inject(method = "close", at = @At("HEAD"))
	private void ephemera$beginClose(CallbackInfo ci) {
		this.ephemera$closing = true;
		this.ephemera$clearEpoch.incrementAndGet();
		GuiRetainedFrameInvalidator.bump();
	}

	@Inject(method = "close", at = @At("TAIL"))
	private void ephemera$endClose(CallbackInfo ci) {
		int epoch = this.ephemera$clearEpoch.incrementAndGet();
		if (ephemera$isOnRenderThread()) {
			ephemera$clearSlotsOnRenderThread(epoch);
		}
		this.ephemera$closing = false;
	}

	@ModifyReturnValue(method = "reload", at = @At("RETURN"))
	private CompletableFuture<Void> ephemera$invalidateGuiRetainedOnReloadComplete(CompletableFuture<Void> future) {
		this.ephemera$clearEpoch.incrementAndGet();
		GuiRetainedFrameInvalidator.bump();
		return future == null ? null : future.whenComplete((v, t) -> {
			this.ephemera$clearEpoch.incrementAndGet();
			GuiRetainedFrameInvalidator.bump();
		});
	}
}
