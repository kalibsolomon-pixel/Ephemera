package com.ephemera.engine.worldgen;

import it.unimi.dsi.fastutil.doubles.DoubleArrayList;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies that {@link DensityGraphReconstruction} initializes every MethodHandle on MC 26.2,
 * executes every {@code invokeExact} reconstruction without failing soft, and reproduces
 * vanilla's exact {@code MulOrAdd} transformed range bounds for ADD, positive MUL, and negative MUL.
 */
class DensityGraphReconstructionTest {
	@Test
	void allHandlesReadyAndReconstructWithVanillaBoundsParity() {
		assertTrue(DensityGraphReconstruction.mappedReady(), "mappedReady");
		assertTrue(DensityGraphReconstruction.shiftedNoiseReady(), "shiftedNoiseReady");
		assertTrue(DensityGraphReconstruction.mulOrAddReady(), "mulOrAddReady");
		assertTrue(DensityGraphReconstruction.findTopSurfaceReady(), "findTopSurfaceReady");
		assertTrue(DensityGraphReconstruction.intervalSelectReady(), "intervalSelectReady");
		assertTrue(DensityGraphReconstruction.markerReady(), "markerReady");

		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();

		DensityFunction base = DensityFunctions.yClampedGradient(0, 64, -2.0, 5.0);
		DensityFunction replacement = DensityFunctions.yClampedGradient(0, 64, -4.0, 10.0);
		DensityFunction.SinglePointContext ctx = new DensityFunction.SinglePointContext(3, 32, -7);

		// 1. Mapped
		DensityFunction origMapped = base.abs();
		DensityFunction rebuiltMapped = DensityGraphReconstruction.mapped(origMapped, replacement);
		assertNotNull(rebuiltMapped);
		assertEquals(replacement.abs().minValue(), rebuiltMapped.minValue(), 1e-9);
		assertEquals(replacement.abs().maxValue(), rebuiltMapped.maxValue(), 1e-9);
		assertEquals(replacement.abs().compute(ctx), rebuiltMapped.compute(ctx), 1e-9);

		// 2. MulOrAdd: ADD, positive MUL, and negative MUL (swapped bounds!)
		DensityFunction origAdd = DensityFunctions.add(base, DensityFunctions.constant(3.5));
		DensityFunction rebuiltAdd = DensityGraphReconstruction.mulOrAdd(origAdd, replacement, 3.5);
		assertNotNull(rebuiltAdd);
		assertEquals(-4.0 + 3.5, rebuiltAdd.minValue(), 1e-9);
		assertEquals(10.0 + 3.5, rebuiltAdd.maxValue(), 1e-9);
		assertEquals(replacement.compute(ctx) + 3.5, rebuiltAdd.compute(ctx), 1e-9);

		DensityFunction origMulPos = DensityFunctions.mul(base, DensityFunctions.constant(2.5));
		DensityFunction rebuiltMulPos = DensityGraphReconstruction.mulOrAdd(origMulPos, replacement, 2.5);
		assertNotNull(rebuiltMulPos);
		assertEquals(-4.0 * 2.5, rebuiltMulPos.minValue(), 1e-9);
		assertEquals(10.0 * 2.5, rebuiltMulPos.maxValue(), 1e-9);
		assertEquals(replacement.compute(ctx) * 2.5, rebuiltMulPos.compute(ctx), 1e-9);

		DensityFunction origMulNeg = DensityFunctions.mul(base, DensityFunctions.constant(-3.0));
		DensityFunction rebuiltMulNeg = DensityGraphReconstruction.mulOrAdd(origMulNeg, replacement, -3.0);
		assertNotNull(rebuiltMulNeg);
		assertEquals(10.0 * -3.0, rebuiltMulNeg.minValue(), 1e-9);
		assertEquals(-4.0 * -3.0, rebuiltMulNeg.maxValue(), 1e-9);
		assertEquals(replacement.compute(ctx) * -3.0, rebuiltMulNeg.compute(ctx), 1e-9);

		// 3. ShiftedNoise
		DensityFunction.NoiseHolder holder = new DensityFunction.NoiseHolder(null, null);
		DensityFunction rebuiltShifted = DensityGraphReconstruction.shiftedNoise(
			base, replacement, base, 0.25, 0.5, holder);
		assertNotNull(rebuiltShifted);

		// 4. FindTopSurface
		DensityFunction rebuiltTop = DensityGraphReconstruction.findTopSurface(base, replacement, -64, 8);
		assertNotNull(rebuiltTop);

		// 5. IntervalSelect
		DensityFunction rebuiltInterval = DensityGraphReconstruction.intervalSelect(
			base, new DoubleArrayList(new double[] {0.0}), List.of(base, replacement));
		assertNotNull(rebuiltInterval);

		// 6. Marker
		DensityFunction origMarker = DensityFunctions.flatCache(base);
		DensityFunction rebuiltMarker = DensityGraphReconstruction.marker(origMarker, replacement);
		assertNotNull(rebuiltMarker);
		assertEquals(origMarker.getClass(), rebuiltMarker.getClass());
		assertEquals(replacement.compute(ctx), rebuiltMarker.compute(ctx), 1e-9);
		assertEquals(replacement.minValue(), rebuiltMarker.minValue(), 1e-9);
		assertEquals(replacement.maxValue(), rebuiltMarker.maxValue(), 1e-9);
	}
}
