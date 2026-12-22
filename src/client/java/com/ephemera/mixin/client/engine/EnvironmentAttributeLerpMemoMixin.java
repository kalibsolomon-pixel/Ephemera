package com.ephemera.mixin.client.engine;

import net.minecraft.world.attribute.LerpFunction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Fog, sky and extraction read the same environment attributes several times per frame, and
 * each read lerps the tick values again, boxing a new {@code Float} or {@code Integer}. The lerp
 * is a pure function of the partial tick and the two tick values, which only change in
 * {@code tick()}, so an identical call returns the previous result.
 */
@Mixin(targets = "net.minecraft.world.attribute.EnvironmentAttributeProbe$ValueProbe")
abstract class EnvironmentAttributeLerpMemoMixin {
	@Unique private boolean ephemera$memoValid;
	@Unique private int ephemera$memoTickBits;
	@Unique private Object ephemera$memoLast;
	@Unique private Object ephemera$memoNew;
	@Unique private Object ephemera$memoResult;

	@SuppressWarnings({"unchecked", "rawtypes"})
	@Redirect(method = "get", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/world/attribute/LerpFunction;apply(FLjava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"))
	private Object ephemera$memoLerp(LerpFunction function, float partialTick, Object lastValue, Object newValue) {
		int bits = Float.floatToRawIntBits(partialTick);
		if (ephemera$memoValid && bits == ephemera$memoTickBits
			&& lastValue == ephemera$memoLast && newValue == ephemera$memoNew) {
			return ephemera$memoResult;
		}
		Object result = function.apply(partialTick, lastValue, newValue);
		ephemera$memoTickBits = bits;
		ephemera$memoLast = lastValue;
		ephemera$memoNew = newValue;
		ephemera$memoResult = result;
		ephemera$memoValid = true;
		return result;
	}
}
