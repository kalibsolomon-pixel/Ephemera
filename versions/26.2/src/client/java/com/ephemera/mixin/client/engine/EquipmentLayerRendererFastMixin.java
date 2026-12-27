package com.ephemera.mixin.client.engine;

import com.ephemera.mixin.ClientMixinIntrospection;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.Arrays;
import java.util.function.Function;
import net.minecraft.client.renderer.entity.layers.EquipmentLayerRenderer;
import net.minecraft.client.resources.model.EquipmentClientInfo;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Eliminates per-armor-piece {@code EquipmentLayerRenderer$LayerTextureKey} allocations and
 * {@code Util.memoize} {@code ConcurrentHashMap} lookups on every rendered armored player/entity.
 *
 * <p>Uses a small bounded renderer-owned identity cache keyed by exact {@link EquipmentClientInfo.LayerType}
 * and {@link EquipmentClientInfo.Layer} object identity (resource reloads produce fresh {@code Layer}
 * instances, so reloaded packs never observe stale textures). Delegates misses to vanilla's
 * {@code layerTextureLookup} without {@code @Overwrite} so companion equipment/trim mods compose cleanly.
 */
@Mixin(EquipmentLayerRenderer.class)
abstract class EquipmentLayerRendererFastMixin {
	@Unique private static final int EPHEMERA$CACHE_CAP = 128;
	@Unique private static final int EPHEMERA$CACHE_MASK = EPHEMERA$CACHE_CAP - 1;
	@Unique private static final String EPHEMERA$RENDER_LAYERS =
		"renderLayers(Lnet/minecraft/client/resources/model/EquipmentClientInfo$LayerType;"
			+ "Lnet/minecraft/resources/ResourceKey;Lnet/minecraft/client/model/Model;Ljava/lang/Object;"
			+ "Lnet/minecraft/world/item/ItemStack;Lcom/mojang/blaze3d/vertex/PoseStack;"
			+ "Lnet/minecraft/client/renderer/SubmitNodeCollector;ILnet/minecraft/resources/Identifier;II)V";

	@Unique private static volatile int ephemera$vanillaClean = -1;

	@Shadow @Final private Function<EquipmentLayerRenderer.LayerTextureKey, Identifier> layerTextureLookup;

	@Unique private EquipmentClientInfo.LayerType[] ephemera$keyTypes;
	@Unique private EquipmentClientInfo.Layer[] ephemera$keyLayers;
	@Unique private EquipmentLayerRenderer.LayerTextureKey[] ephemera$keys;
	@Unique private Identifier[] ephemera$textures;
	@Unique private int ephemera$cachedCount;
	@Unique private int ephemera$lastHitSlotPlusOne;

	@Unique
	private void ephemera$ensureCache() {
		if (this.ephemera$keys == null) {
			this.ephemera$keyTypes = new EquipmentClientInfo.LayerType[EPHEMERA$CACHE_CAP];
			this.ephemera$keyLayers = new EquipmentClientInfo.Layer[EPHEMERA$CACHE_CAP];
			this.ephemera$keys = new EquipmentLayerRenderer.LayerTextureKey[EPHEMERA$CACHE_CAP];
			this.ephemera$textures = new Identifier[EPHEMERA$CACHE_CAP];
		}
	}

	@Unique
	private boolean ephemera$canUseFastCache() {
		if (((Object) this).getClass() != EquipmentLayerRenderer.class) {
			return false;
		}
		int clean = ephemera$vanillaClean;
		if (clean < 0) {
			clean = ClientMixinIntrospection.hasForeignMethodHooks(EquipmentLayerRenderer.class) ? 0 : 1;
			ephemera$vanillaClean = clean;
		}
		return clean == 1;
	}

	@WrapOperation(
		method = EPHEMERA$RENDER_LAYERS,
		at = @At(
			value = "NEW",
			target = "(Lnet/minecraft/client/resources/model/EquipmentClientInfo$LayerType;Lnet/minecraft/client/resources/model/EquipmentClientInfo$Layer;)Lnet/minecraft/client/renderer/entity/layers/EquipmentLayerRenderer$LayerTextureKey;"
		)
	)
	private EquipmentLayerRenderer.LayerTextureKey ephemera$internLayerTextureKey(
			EquipmentClientInfo.LayerType layerType, EquipmentClientInfo.Layer layer,
			Operation<EquipmentLayerRenderer.LayerTextureKey> original) {
		if (layerType == null || layer == null || !ephemera$canUseFastCache()) {
			ephemera$lastHitSlotPlusOne = 0;
			return original.call(layerType, layer);
		}
		ephemera$ensureCache();
		int slot = ephemera$slot(layerType, layer);
		for (int p = 0; p < 8; p++) {
			int idx = (slot + p) & EPHEMERA$CACHE_MASK;
			EquipmentLayerRenderer.LayerTextureKey existing = ephemera$keys[idx];
			if (existing == null) {
				if (ephemera$cachedCount >= (EPHEMERA$CACHE_CAP >> 1)) {
					ephemera$clearLayerCache();
					idx = slot;
				}
				EquipmentLayerRenderer.LayerTextureKey created = original.call(layerType, layer);
				ephemera$keyTypes[idx] = layerType;
				ephemera$keyLayers[idx] = layer;
				ephemera$keys[idx] = created;
				ephemera$textures[idx] = null;
				ephemera$cachedCount++;
				ephemera$lastHitSlotPlusOne = idx + 1;
				return created;
			}
			if (ephemera$keyTypes[idx] == layerType && ephemera$keyLayers[idx] == layer) {
				ephemera$lastHitSlotPlusOne = idx + 1;
				return existing;
			}
		}
		ephemera$lastHitSlotPlusOne = 0;
		return original.call(layerType, layer);
	}

	@WrapOperation(
		method = EPHEMERA$RENDER_LAYERS,
		at = @At(
			value = "INVOKE",
			target = "Ljava/util/function/Function;apply(Ljava/lang/Object;)Ljava/lang/Object;",
			ordinal = 0
		)
	)
	private Object ephemera$lookupLayerTextureFast(Function<?, ?> fn, Object key, Operation<Object> original) {
		int idx = ephemera$lastHitSlotPlusOne - 1;
		ephemera$lastHitSlotPlusOne = 0;
		if (fn == this.layerTextureLookup && idx >= 0 && ephemera$keys != null && ephemera$keys[idx] == key) {
			Identifier cached = ephemera$textures[idx];
			if (cached != null) {
				return cached;
			}
			Object resolved = original.call(fn, key);
			if (resolved instanceof Identifier id) {
				ephemera$textures[idx] = id;
			}
			return resolved;
		}
		return original.call(fn, key);
	}

	@Unique
	private static int ephemera$slot(EquipmentClientInfo.LayerType layerType, EquipmentClientInfo.Layer layer) {
		int h = (layerType.ordinal() * 0x9E3779B9) ^ System.identityHashCode(layer);
		h ^= (h >>> 16);
		return h & EPHEMERA$CACHE_MASK;
	}

	@Unique
	private void ephemera$clearLayerCache() {
		Arrays.fill(ephemera$keyTypes, null);
		Arrays.fill(ephemera$keyLayers, null);
		Arrays.fill(ephemera$keys, null);
		Arrays.fill(ephemera$textures, null);
		ephemera$cachedCount = 0;
	}
}
