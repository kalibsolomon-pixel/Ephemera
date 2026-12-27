package com.ephemera.mixin.client.item;

import net.minecraft.client.renderer.item.RangeSelectItemModel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Caches the last resolved threshold bucket on each {@link RangeSelectItemModel} (e.g., compass and
 * clock models with 32–64 sorted thresholds), replacing per-frame {@code Arrays.binarySearch} calls
 * in {@code update()} with two float comparisons while preserving exact {@code Float.compare}
 * semantics for duplicates and signed zero.
 */
@Mixin(RangeSelectItemModel.class)
abstract class RangeSelectItemModelFastMixin {
	@Shadow
	private static int lastIndexLessOrEqual(float[] thresholds, float value) {
		throw new AssertionError();
	}

	@Unique private int ephemera$lastIdx = -2;

	@Redirect(
		method = "update",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/item/RangeSelectItemModel;lastIndexLessOrEqual([FF)I")
	)
	private int ephemera$cachedLastIndexLessOrEqual(float[] thresholds, float value) {
		int len = thresholds.length;
		// Vanilla uses a linear `>` scan for <16 thresholds (where -0.0f matches +0.0f) and
		// Arrays.binarySearch (Float.compare) for >=16 thresholds; only cache the binary-search path.
		if (len < 16) {
			return lastIndexLessOrEqual(thresholds, value);
		}
		int idx = this.ephemera$lastIdx;
		if (idx == -1) {
			if (len == 0 || Float.compare(value, thresholds[0]) < 0) {
				return -1;
			}
		} else if (idx >= 0 && idx < len) {
			int cmpLow = Float.compare(value, thresholds[idx]);
			if (cmpLow > 0) {
				if (idx + 1 == len || Float.compare(value, thresholds[idx + 1]) < 0) {
					return idx;
				}
			} else if (cmpLow == 0
				&& (idx == 0 || Float.compare(thresholds[idx - 1], value) < 0)
				&& (idx + 1 == len || Float.compare(value, thresholds[idx + 1]) < 0)) {
				return idx;
			}
		}
		int resolved = lastIndexLessOrEqual(thresholds, value);
		this.ephemera$lastIdx = resolved;
		return resolved;
	}
}
