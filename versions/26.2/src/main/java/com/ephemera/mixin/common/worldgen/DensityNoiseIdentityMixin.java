package com.ephemera.mixin.common.worldgen;

import com.ephemera.EphemeraCommon;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import net.minecraft.world.level.levelgen.DensityFunction;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Single-visit identity for vanilla {@code mapChildren}: the noise holder maps to itself.
 * Vanilla re-walks the entire noise-router graph 8x per generated chunk (NoiseRouter + 6
 * climate sampler parameters + finalDensity), rebuilding every immutable node per walk even when
 * all mapped children are identity-equal.
 *
 * <p>Applies the visitor exactly once and never falls through: identity returns {@code this},
 * otherwise reconstructs the exact node vanilla's body builds —
 * {@code new Noise(mapped, xzScale, yScale)}. A HEAD pre-apply that falls through makes vanilla
 * call {@code visitNoise} a second time on every non-identity subtree (the wave-5 O(2^d)
 * double-visit bug); single-apply is vanilla semantics, so this is a correctness fix as much as a
 * performance one. {@code Noise} is a protected nested record whose canonical constructor is
 * protected, so the node is rebuilt through a cached reflective constructor handle (same
 * technique as {@code DensityGraphReconstruction}); a failed resolve logs once and leaves the
 * vanilla body in place.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$Noise")
public abstract class DensityNoiseIdentityMixin {
	@Shadow private DensityFunction.NoiseHolder noise;
	@Shadow private double xzScale;
	@Shadow private double yScale;

	@Unique
	private static final @Nullable MethodHandle EPHEMERA$CTOR = ephemera$resolveCtor();

	@Unique
	private static @Nullable MethodHandle ephemera$resolveCtor() {
		try {
			Class<?> type = Class.forName(
				"net.minecraft.world.level.levelgen.DensityFunctions$Noise",
				false,
				DensityNoiseIdentityMixin.class.getClassLoader()
			);
			Constructor<?> ctor = type.getDeclaredConstructor(
				DensityFunction.NoiseHolder.class, double.class, double.class
			);
			ctor.setAccessible(true);
			return MethodHandles.lookup().unreflectConstructor(ctor).asType(MethodType.methodType(
				DensityFunction.class, DensityFunction.NoiseHolder.class, double.class, double.class
			));
		} catch (Throwable t) {
			EphemeraCommon.LOGGER.warn("DensityNoiseIdentityMixin ctor resolve failed: {}", t.toString());
			return null;
		}
	}

	@Inject(method = "mapChildren", at = @At("HEAD"), cancellable = true)
	private void ephemera$singleVisitIdentity(DensityFunction.Visitor visitor, CallbackInfoReturnable<DensityFunction> cir) {
		if (!EphemeraCommon.config().engineFastWorldgenNoise) {
			return;
		}
		DensityFunction.NoiseHolder mapped = visitor.visitNoise(this.noise);
		if (mapped == this.noise) {
			cir.setReturnValue((DensityFunction) (Object) this);
			return;
		}
		MethodHandle ctor = EPHEMERA$CTOR;
		if (ctor != null) {
			try {
				cir.setReturnValue((DensityFunction) ctor.invokeExact(mapped, this.xzScale, this.yScale));
				return;
			} catch (Throwable ignored) {
				// Fall through: vanilla mapChildren runs, visiting the holder a second time.
			}
		}
	}
}
