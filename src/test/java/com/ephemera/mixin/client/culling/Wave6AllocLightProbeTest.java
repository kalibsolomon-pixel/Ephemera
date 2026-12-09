package com.ephemera.mixin.client.culling;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import net.minecraft.core.BlockPos;
import net.minecraft.core.BlockPos.MutableBlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

/**
 * Covers the Wave 6B {@link EntityLightProbeFastMixin} primitive replication: the
 * shift-free {@code Mth.floor} composition fed into a {@link MutableBlockPos} must select exactly
 * the same block as vanilla's two-step {@code BlockPos.containing(getLightProbePosition(...))}
 * over every practical coordinate range, including negatives and integer boundaries, and the
 * cleanliness gates must fail closed for foreign class shapes.
 */
final class Wave6AllocLightProbeTest {
	private static final double[] DELTAS = {0.0d, 0.25d, 0.5d, 0.9999999d, 1.0d};
	private static final double[] OLD_COORDS = {-8.5d, -1.0d, 0.0d, 1.0d, 16.25d, 3029.75d};
	private static final double[] NEW_COORDS = {-7.25d, -0.125d, 0.125d, 1.5d, 16.75d, 3031.0d};
	private static final float[] EYE_HEIGHTS = {0.0f, 0.42f, 1.62f, 1.8f};

	@Test
	void replicatedMathMatchesVanillaContainingOverThePracticalGrid() {
		for (double delta : DELTAS) {
			for (double xo : OLD_COORDS) {
				for (double nx : NEW_COORDS) {
					for (float eyeHeight : EYE_HEIGHTS) {
						double x = Mth.lerp(delta, xo, nx);
						double y = Mth.lerp(delta, xo, nx) + (double) eyeHeight;
						double z = Mth.lerp(delta, xo, nx);

						MutableBlockPos fast = new MutableBlockPos()
							.set(Mth.floor(x), Mth.floor(y), Mth.floor(z));
						BlockPos vanilla = BlockPos.containing(new Vec3(x, y, z));
						assertEquals(vanilla, fast,
							"fast path (" + x + ", " + y + ", " + z + ") must equal BlockPos.containing");
						assertEquals(vanilla.getX(), fast.getX());
						assertEquals(vanilla.getY(), fast.getY());
						assertEquals(vanilla.getZ(), fast.getZ());
					}
				}
			}
		}
	}

	@Test
	void negativeAndBoundaryCoordinatesStayExact() {
		// floor(lerp(0.5, -5, 0)) = floor(-2.5) = -3, floor(-0.25 + 1.62) = 1, floor(4.99…) = 4.
		assertEquals(new BlockPos(-3, 1, 4), new MutableBlockPos().set(
			Mth.floor(Mth.lerp(0.5d, -5.0d, 0.0d)),
			Mth.floor(Mth.lerp(0.0d, -0.25d, -0.25d) + (double) 1.62f),
			Mth.floor(4.9999999999d)));
		// floor(lerp(0.75, -5, 0)) = floor(-1.25) = -2, floor(lerp(1.0, …) + 1.62) = 1, floor(5.0) = 5.
		assertEquals(new BlockPos(-2, 1, 5), new MutableBlockPos().set(
			Mth.floor(Mth.lerp(0.75d, -5.0d, 0.0d)),
			Mth.floor(Mth.lerp(1.0d, -0.25d, -0.25d) + (double) 1.62f),
			Mth.floor(5.0d)));
		assertEquals(-1, Mth.floor(-0.0000001d), "floor must snap below zero like vanilla's first block");
	}

	@Test
	void rendererCleanlinessFailsClosedForOverrideAndForeignShapes() throws Exception {
		ClassValue<?> rendererClean = staticClassValue("EPHEMERA$RENDERER_CLEAN");
		// Plain renderer hierarchies without light-level overrides are admitted...
		assertTrue((Boolean) rendererClean.get(PlainRendererProbe.class));
		// ...subclasses overriding a light-level hook are rejected (they could retain the pos)...
		assertFalse((Boolean) rendererClean.get(OverridingRendererProbe.class));
		// ...and so is anything descending through an overriding intermediary.
		assertFalse((Boolean) rendererClean.get(DeepOverridingRendererProbe.class));

		ClassValue<?> entityClean = staticClassValue("EPHEMERA$ENTITY_CLEAN");
		// The walk only admits classes whose resolved getLightProbePosition is Entity's own body;
		// foreign class shapes with no such method fail closed.
		assertFalse((Boolean) entityClean.get(PlainRendererProbe.class));
		assertFalse((Boolean) entityClean.get(Object.class));
	}

	private static ClassValue<?> staticClassValue(String name) throws Exception {
		Field f = EntityLightProbeFastMixin.class.getDeclaredField(name);
		f.setAccessible(true);
		return (ClassValue<?>) f.get(null);
	}

	private abstract static class PlainRendererProbe {
	}

	private abstract static class OverridingRendererProbe {
		public int getBlockLightLevel() {
			return 0;
		}
	}

	private abstract static class DeepOverridingRendererProbe extends OverridingRendererProbe {
	}
}
