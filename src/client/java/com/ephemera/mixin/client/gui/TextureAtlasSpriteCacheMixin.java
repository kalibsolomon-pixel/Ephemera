package com.ephemera.mixin.client.gui;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.systems.RenderSystem;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Render-thread 2-way set-associative identity cache (64 slots) for
 * {@link TextureAtlas#getSprite(Identifier)}.
 *
 * <p>GUI rendering calls {@code GuiGraphicsExtractor.blitSprite} tens to hundreds of times per
 * frame with static {@link Identifier} constants, probing {@code ImmutableCollections$MapN} with
 * string hashing and equality on every call. Caching by reference identity cuts GUI sprite lookup
 * cost to a single array load and pointer comparison, and invalidates immediately on atlas
 * upload or teardown.
 */
@Mixin(TextureAtlas.class)
abstract class TextureAtlasSpriteCacheMixin {
	@Unique private static final int EPHEMERA$SETS = 32;
	@Unique private static final int EPHEMERA$SET_MASK = EPHEMERA$SETS - 1;
	@Unique private static final int EPHEMERA$SLOTS = EPHEMERA$SETS * 2;
	@Unique private static volatile Thread ephemera$renderThread;

	@Unique private final AtomicInteger ephemera$epoch = new AtomicInteger();
	@Unique private int ephemera$seenEpoch;
	@Unique private final Identifier[] ephemera$keys = new Identifier[EPHEMERA$SLOTS];
	@Unique private final TextureAtlasSprite[] ephemera$vals = new TextureAtlasSprite[EPHEMERA$SLOTS];
	@Unique private final byte[] ephemera$victim = new byte[EPHEMERA$SETS];

	@Unique
	private static boolean ephemera$isRenderThread() {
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
	private void ephemera$clearCache(int epoch) {
		this.ephemera$seenEpoch = epoch;
		Arrays.fill(this.ephemera$keys, null);
		Arrays.fill(this.ephemera$vals, null);
	}

	@WrapOperation(
		method = "getSprite",
		at = @At(value = "INVOKE", target = "Ljava/util/Map;getOrDefault(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;")
	)
	private Object ephemera$lookupSpriteIdentity(
		Map<?, ?> map,
		Object key,
		Object defaultValue,
		Operation<Object> original
	) {
		if (!(key instanceof Identifier id) || defaultValue == null || !ephemera$isRenderThread()) {
			return original.call(map, key, defaultValue);
		}
		int epoch = this.ephemera$epoch.get();
		if (epoch != this.ephemera$seenEpoch) {
			ephemera$clearCache(epoch);
		}
		int set = ((System.identityHashCode(id) * 0x9E3779B9) >>> 27) & EPHEMERA$SET_MASK;
		int s0 = set << 1;
		Identifier[] keys = this.ephemera$keys;
		TextureAtlasSprite[] vals = this.ephemera$vals;
		if (keys[s0] == id) {
			this.ephemera$victim[set] = 1;
			return vals[s0];
		}
		int s1 = s0 + 1;
		if (keys[s1] == id) {
			this.ephemera$victim[set] = 0;
			return vals[s1];
		}
		Object resolved = original.call(map, key, defaultValue);
		if (resolved instanceof TextureAtlasSprite sprite && this.ephemera$epoch.get() == epoch) {
			int victim = this.ephemera$victim[set] & 1;
			int slot = s0 + victim;
			this.ephemera$victim[set] = (byte) (victim ^ 1);
			keys[slot] = id;
			vals[slot] = sprite;
		}
		return resolved;
	}

	@Inject(method = "upload", at = {@At("HEAD"), @At("RETURN")})
	private void ephemera$invalidateOnUpload(CallbackInfo ci) {
		this.ephemera$epoch.incrementAndGet();
	}

	@Inject(method = "clearTextureData", at = @At("HEAD"))
	private void ephemera$invalidateOnClear(CallbackInfo ci) {
		int epoch = this.ephemera$epoch.incrementAndGet();
		if (ephemera$isRenderThread()) {
			ephemera$clearCache(epoch);
		}
	}
}
