package com.ephemera.mixin.client.fastwrite;

import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import net.minecraft.SharedConstants;
import net.minecraft.client.renderer.feature.phase.FeatureRenderPhase;
import net.minecraft.client.renderer.feature.phase.SimpleFeatureRenderPhase;
import net.minecraft.client.renderer.feature.submit.SubmitNode;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Eliminates empty-phase scans in {@link SimpleFeatureRenderPhase#isEmpty()}, {@code clear()}, and
 * {@code sortInto()} via a 64-bit active-feature bitmask (falling back cleanly if more than 64
 * feature types are registered), and avoids allocating a {@code HashMap$Values} view / iterator
 * inside {@code sortFeatureInto} when a feature type has no batched submits.
 */
@Mixin(SimpleFeatureRenderPhase.class)
abstract class SimpleFeatureRenderPhaseSortFastMixin {
	@Shadow private SimpleFeatureRenderPhase.FeatureSubmits<?>[] submitsByFeature;

	@Shadow
	private static <V> V[] maybeShuffle(V[] values) {
		throw new AssertionError();
	}

	@Shadow
	private static <Submit extends SubmitNode> void sortFeatureInto(
		FeatureRenderPhase.Output output, SimpleFeatureRenderPhase.FeatureSubmits<Submit> submits
	) {
		throw new AssertionError();
	}

	@Unique private long ephemera$dirtyMask;
	@Unique private long ephemera$allocatedMask;
	@Unique private boolean ephemera$overflow;

	@Inject(method = "submit", at = @At("TAIL"))
	private void ephemera$trackSubmittedFeature(SubmitNode submit, CallbackInfo ci) {
		int id = submit.featureType().id();
		if (id >= 0 && id < 64) {
			long bit = 1L << id;
			this.ephemera$dirtyMask |= bit;
			this.ephemera$allocatedMask |= bit;
		} else {
			this.ephemera$overflow = true;
		}
	}

	/**
	 * @author Ephemera
	 * @reason O(1) bitmask emptiness check replacing the per-phase 16-slot array scan.
	 */
	@Overwrite
	public boolean isEmpty() {
		if (!this.ephemera$overflow) {
			return this.ephemera$dirtyMask == 0L;
		}
		for (SimpleFeatureRenderPhase.FeatureSubmits<?> submits : this.submitsByFeature) {
			if (submits != null && !submits.isEmpty()) {
				return false;
			}
		}
		return true;
	}

	/**
	 * @author Ephemera
	 * @reason Iterates only dirty feature slots in ascending feature-ID order when shuffle debug is off.
	 */
	@Overwrite
	public void sortInto(FeatureRenderPhase.Output output) {
		if (!this.ephemera$overflow && !SharedConstants.DEBUG_SHUFFLE_MODELS) {
			long dirty = this.ephemera$dirtyMask;
			SimpleFeatureRenderPhase.FeatureSubmits<?>[] arr = this.submitsByFeature;
			while (dirty != 0L) {
				int id = Long.numberOfTrailingZeros(dirty);
				dirty &= dirty - 1L;
				SimpleFeatureRenderPhase.FeatureSubmits<?> submits = arr[id];
				if (submits != null) {
					sortFeatureInto(output, submits);
				}
			}
			this.clear();
			return;
		}
		for (SimpleFeatureRenderPhase.FeatureSubmits<?> submits : maybeShuffle(this.submitsByFeature)) {
			if (submits != null) {
				sortFeatureInto(output, submits);
			}
		}
		this.clear();
	}

	/**
	 * @author Ephemera
	 * @reason Iterates only allocated feature slots while preserving exact 1-frame empty-slot eviction.
	 */
	@Overwrite
	public void clear() {
		this.ephemera$dirtyMask = 0L;
		SimpleFeatureRenderPhase.FeatureSubmits<?>[] arr = this.submitsByFeature;
		if (!this.ephemera$overflow) {
			long alloc = this.ephemera$allocatedMask;
			if (alloc == 0L) {
				return;
			}
			long remaining = alloc;
			while (remaining != 0L) {
				int id = Long.numberOfTrailingZeros(remaining);
				long bit = remaining & -remaining;
				remaining ^= bit;
				SimpleFeatureRenderPhase.FeatureSubmits<?> submits = arr[id];
				if (submits == null) {
					alloc ^= bit;
				} else if (submits.isEmpty()) {
					arr[id] = null;
					alloc ^= bit;
				} else {
					submits.clear();
				}
			}
			this.ephemera$allocatedMask = alloc;
			return;
		}
		for (int i = 0; i < arr.length; i++) {
			SimpleFeatureRenderPhase.FeatureSubmits<?> submits = arr[i];
			if (submits != null) {
				if (submits.isEmpty()) {
					arr[i] = null;
				} else {
					submits.clear();
				}
			}
		}
	}

	@Redirect(
		method = "sortFeatureInto",
		at = @At(value = "INVOKE", target = "Ljava/util/Map;values()Ljava/util/Collection;")
	)
	@SuppressWarnings({"rawtypes", "unchecked"})
	private static Collection ephemera$skipEmptyBatchValues(Map batches) {
		return batches.isEmpty() ? Collections.emptyList() : batches.values();
	}

	@Redirect(
		method = "sortFeatureInto",
		at = @At(value = "INVOKE", target = "Ljava/util/Collection;iterator()Ljava/util/Iterator;")
	)
	@SuppressWarnings({"rawtypes", "unchecked"})
	private static Iterator ephemera$skipEmptyBatchIterator(Collection batches) {
		return batches.isEmpty() ? Collections.emptyIterator() : batches.iterator();
	}
}
