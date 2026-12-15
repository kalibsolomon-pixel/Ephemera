package com.ephemera.mixin.client.gui;

import com.ephemera.mixin.ClientMixinIntrospection;
import com.ephemera.render.gui.GuiItemBakingManager;
import com.ephemera.render.gui.GuiRetainedFrameInvalidator;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.Arrays;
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
	// Render-thread-only 2-way x 32-set (64-slot) reference-identity cache for TextureManager.getTexture(Identifier).
	// Holds all hot atlases plus Aurora's UiLayerCache HUD panels simultaneously with zero conflict thrashing,
	// while standing down if any foreign mixin touches TextureManager.
	@Unique private static final int EPHEMERA$CACHE_SETS = 32;
	@Unique private static final int EPHEMERA$CACHE_SET_MASK = EPHEMERA$CACHE_SETS - 1;
	@Unique private static final int EPHEMERA$CACHE_SLOTS = EPHEMERA$CACHE_SETS * 2;
	@Unique private static volatile Thread ephemera$renderThread;
	@Unique private static int ephemera$mruAllowedState; // 0 = unknown, 1 = allowed, -1 = blocked

	@Unique private final AtomicInteger ephemera$clearEpoch = new AtomicInteger();
	@Unique private int ephemera$seenEpoch;
	@Unique private volatile boolean ephemera$closing;
	@Unique private final Object[] ephemera$keys = new Object[EPHEMERA$CACHE_SLOTS];
	@Unique private final Object[] ephemera$vals = new Object[EPHEMERA$CACHE_SLOTS];
	@Unique private final byte[] ephemera$victim = new byte[EPHEMERA$CACHE_SETS];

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
		Arrays.fill(this.ephemera$keys, null);
		Arrays.fill(this.ephemera$vals, null);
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
		int set = ((System.identityHashCode(key) * 0x9E3779B9) >>> 27) & EPHEMERA$CACHE_SET_MASK;
		int s0 = set << 1;
		if (epoch != this.ephemera$seenEpoch) {
			ephemera$clearSlotsOnRenderThread(epoch);
		} else {
			Object[] keys = this.ephemera$keys;
			if (keys[s0] == key) {
				this.ephemera$victim[set] = 1;
				return this.ephemera$vals[s0];
			}
			int s1 = s0 + 1;
			if (keys[s1] == key) {
				this.ephemera$victim[set] = 0;
				return this.ephemera$vals[s1];
			}
		}
		Object value = original.call(map, key);
		if (value != null && !this.ephemera$closing && this.ephemera$clearEpoch.get() == epoch) {
			int victim = this.ephemera$victim[set] & 1;
			int slot = s0 + victim;
			this.ephemera$victim[set] = (byte) (victim ^ 1);
			this.ephemera$keys[slot] = key;
			this.ephemera$vals[slot] = value;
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
