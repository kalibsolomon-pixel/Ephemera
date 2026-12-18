package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.DispatchSettings;
import com.ephemera.render.backend.GlStateCache;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.opengl.GlStateManager;
import com.mojang.blaze3d.opengl.VertexArrayCache.VertexArray;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.util.List;
import java.util.Map;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Direct-mapped VAO lookup cache for MC 26.2 OpenGL {@code VertexArrayCache$Separate}.
 * {@code GlCommandEncoder} passes each pipeline's per-pipeline {@code vertexFormatPerBuffer} array
 * (~100+ distinct pipeline arrays sharing ~15 distinct {@link VertexFormat} instances), which
 * thrashes a 32-slot array-identity table. Keying single-element bindings directly by
 * {@code elements[0]} ({@link VertexFormat} identity) collapses ~100+ pipelines to ~15 keys in 32
 * slots while also preserving {@code stepRate} (strictly stronger than {@link VertexFormat#equals})
 * and eliminating {@code @Share} local-ref box allocations on the render-thread non-reentrant path.
 */
@Mixin(targets = "com.mojang.blaze3d.opengl.VertexArrayCache$Separate")
abstract class SeparateVertexArrayCacheMixin {
	@Unique private static final int EPHEMERA_CACHE_SIZE = 128;
	@Unique private static final int EPHEMERA_CACHE_MASK = EPHEMERA_CACHE_SIZE - 1;
	@Unique private final VertexFormat[] ephemera$singleKeys = new VertexFormat[EPHEMERA_CACHE_SIZE];
	@Unique private final VertexArray[] ephemera$singleArrays = new VertexArray[EPHEMERA_CACHE_SIZE];
	@Unique private final VertexFormat[][] ephemera$multiSnapshots = new VertexFormat[EPHEMERA_CACHE_SIZE][];
	@Unique private final VertexArray[] ephemera$multiArrays = new VertexArray[EPHEMERA_CACHE_SIZE];

	// Per-call state for this render-thread-only, non-reentrant bindVertexArray method.
	// Reset unconditionally on every entry to ephemera$useIdentityKey and on RETURN.
	@Unique private int ephemera$pendingSlot = -1;
	@Unique private boolean ephemera$pendingSingle;
	@Unique private boolean ephemera$pendingHit;
	@Unique private VertexFormat ephemera$pendingSingleFormat;
	@Unique private VertexArray ephemera$pendingDirectHitArray;
	// 1-entry MRU on exact multi-buffer pipeline array identity (immutable per pipeline).
	@Unique private Object[] ephemera$lastMultiRef;
	@Unique private VertexFormat[] ephemera$lastMultiSnapshot;
	@Unique private VertexArray ephemera$lastMultiArray;

	@Unique
	private static boolean ephemera$sameFormats(VertexFormat[] snapshot, Object[] elements) {
		if (snapshot == null || snapshot.length != elements.length) {
			return false;
		}
		for (int i = 0; i < snapshot.length; i++) {
			if (snapshot[i] != elements[i]) {
				return false;
			}
		}
		return true;
	}

	@WrapOperation(method = "bindVertexArray", at = @At(value = "INVOKE",
		target = "Ljava/util/Arrays;asList([Ljava/lang/Object;)Ljava/util/List;"))
	private List<?> ephemera$useIdentityKey(Object[] elements, Operation<List<?>> original) {
		this.ephemera$pendingSlot = -1;
		this.ephemera$pendingSingle = false;
		this.ephemera$pendingHit = false;
		this.ephemera$pendingSingleFormat = null;
		this.ephemera$pendingDirectHitArray = null;
		if (!DispatchSettings.glDispatch() || elements == null || elements.length == 0) {
			return original.call((Object) elements);
		}
		if (elements.length == 1) {
			// Vanilla permits null format slots; never match empty null cache slots.
			if (!(elements[0] instanceof VertexFormat format)) {
				return original.call((Object) elements);
			}
			int h = System.identityHashCode(format);
			int slot = (h ^ (h >>> 16)) & EPHEMERA_CACHE_MASK;
			this.ephemera$pendingSlot = slot;
			this.ephemera$pendingSingle = true;
			this.ephemera$pendingSingleFormat = format;
			if (this.ephemera$singleKeys[slot] == format && this.ephemera$singleArrays[slot] != null) {
				this.ephemera$pendingHit = true;
				return null; // The paired Map.get wrapper returns the cached VAO.
			}
			return original.call((Object) elements);
		}
		if (elements == this.ephemera$lastMultiRef && this.ephemera$lastMultiArray != null
				&& ephemera$sameFormats(this.ephemera$lastMultiSnapshot, elements)) {
			this.ephemera$pendingHit = true;
			this.ephemera$pendingDirectHitArray = this.ephemera$lastMultiArray;
			return null;
		}
		int h = 1;
		for (int i = 0; i < elements.length; i++) {
			h = 31 * h + System.identityHashCode(elements[i]);
		}
		int slot = (h ^ (h >>> 16)) & EPHEMERA_CACHE_MASK;
		this.ephemera$pendingSlot = slot;
		VertexFormat[] snap = this.ephemera$multiSnapshots[slot];
		VertexArray hitArr = this.ephemera$multiArrays[slot];
		if (hitArr != null && ephemera$sameFormats(snap, elements)) {
			this.ephemera$pendingHit = true;
			this.ephemera$lastMultiRef = elements;
			this.ephemera$lastMultiSnapshot = snap;
			this.ephemera$lastMultiArray = hitArr;
			return null;
		}
		// 2-way linear probe fallback avoids direct-mapped hash collisions & repeated formats.clone().
		int slot2 = (slot + 1) & EPHEMERA_CACHE_MASK;
		VertexFormat[] snap2 = this.ephemera$multiSnapshots[slot2];
		VertexArray hitArr2 = this.ephemera$multiArrays[slot2];
		if (hitArr2 != null && ephemera$sameFormats(snap2, elements)) {
			this.ephemera$pendingSlot = slot2;
			this.ephemera$pendingHit = true;
			this.ephemera$lastMultiRef = elements;
			this.ephemera$lastMultiSnapshot = snap2;
			this.ephemera$lastMultiArray = hitArr2;
			return null;
		}
		if (this.ephemera$multiArrays[slot] != null && this.ephemera$multiArrays[slot2] == null) {
			this.ephemera$pendingSlot = slot2;
		}
		return original.call((Object) elements);
	}

	@WrapOperation(method = "bindVertexArray", at = @At(value = "INVOKE",
		target = "Ljava/util/Map;get(Ljava/lang/Object;)Ljava/lang/Object;"))
	private Object ephemera$lookupVertexArray(Map<?, ?> cache, Object key, Operation<Object> original) {
		if (key == null && this.ephemera$pendingHit) {
			VertexArray direct = this.ephemera$pendingDirectHitArray;
			if (direct != null) {
				return direct;
			}
			int slot = this.ephemera$pendingSlot;
			if (slot >= 0) {
				return this.ephemera$pendingSingle
					? this.ephemera$singleArrays[slot]
					: this.ephemera$multiArrays[slot];
			}
		}
		return original.call(cache, key);
	}

	// The hit path re-binds vao.id on every draw — even when that exact VAO is already bound
	// from the previous draw. GlStateCache tracks the true bound VAO (all binds route through
	// GlStateManager._glBindVertexArray), so skip the redundant driver call. Plain @Redirect
	// avoids @WrapOperation's per-draw Object[]{Integer} varargs boxing (~9.4 MB / 6s).
	@Redirect(method = "bindVertexArray", at = @At(value = "INVOKE",
		target = "Lcom/mojang/blaze3d/opengl/GlStateManager;_glBindVertexArray(I)V"))
	private void ephemera$skipRedundantVaoBind(int vaoId) {
		if (DispatchSettings.glDispatch() && GlStateCache.isVertexArrayBound(vaoId)) {
			return;
		}
		GlStateManager._glBindVertexArray(vaoId);
	}

	@ModifyReturnValue(method = "bindVertexArray", at = @At("RETURN"))
	private VertexArray ephemera$rememberVertexArray(VertexArray result,
			@Local(argsOnly = true) VertexFormat[] formats) {
		int slot = this.ephemera$pendingSlot;
		boolean hit = this.ephemera$pendingHit;
		boolean single = this.ephemera$pendingSingle;
		VertexFormat singleFmt = this.ephemera$pendingSingleFormat;
		this.ephemera$pendingSlot = -1;
		this.ephemera$pendingSingle = false;
		this.ephemera$pendingHit = false;
		this.ephemera$pendingSingleFormat = null;
		this.ephemera$pendingDirectHitArray = null;
		if (hit || slot < 0 || result == null) {
			return result;
		}
		if (single) {
			if (singleFmt != null) {
				this.ephemera$singleKeys[slot] = singleFmt;
				this.ephemera$singleArrays[slot] = result;
			}
		} else if (formats != null && formats.length > 1) {
			VertexFormat[] snap = formats.clone();
			this.ephemera$multiSnapshots[slot] = snap;
			this.ephemera$multiArrays[slot] = result;
			this.ephemera$lastMultiRef = formats;
			this.ephemera$lastMultiSnapshot = snap;
			this.ephemera$lastMultiArray = result;
		}
		return result;
	}
}
