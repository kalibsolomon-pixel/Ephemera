package com.ephemera.mixin.client.particle;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Field;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;

final class WaveMParticleLazyBoxTest {
	@Test
	void lazyPrimitiveBoundingBoxMatchesVanillaSetPosSetSizeAndShift() throws Exception {
		ParticleMoveFastMixin p = new ParticleMoveFastMixin() {};
		Field bbField = ParticleMoveFastMixin.class.getDeclaredField("bb");
		Field widthField = ParticleMoveFastMixin.class.getDeclaredField("bbWidth");
		Field heightField = ParticleMoveFastMixin.class.getDeclaredField("bbHeight");
		Field xField = ParticleMoveFastMixin.class.getDeclaredField("x");
		Field yField = ParticleMoveFastMixin.class.getDeclaredField("y");
		Field zField = ParticleMoveFastMixin.class.getDeclaredField("z");
		bbField.setAccessible(true);
		widthField.setAccessible(true);
		heightField.setAccessible(true);
		xField.setAccessible(true);
		yField.setAccessible(true);
		zField.setAccessible(true);

		AABB initial = new AABB(0.0, 0.0, 0.0, 0.0, 0.0, 0.0);
		bbField.set(p, initial);
		widthField.setFloat(p, 0.6F);
		heightField.setFloat(p, 1.8F);

		// setSize before setPos matches vanilla Particle.<init> sequence without materializing bb.
		p.setSize(0.2F, 0.2F);
		assertSame(initial, bbField.get(p));

		p.setPos(10.5, 64.25, -3.75);
		assertSame(initial, bbField.get(p));

		// Multiple no-collision shifts update x/y/z and never materialize bb.
		p.ephemera$shiftBoundingBox(0.1, 0.05, -0.2);
		p.ephemera$shiftBoundingBox(-0.025, 0.075, 0.125);
		assertSame(initial, bbField.get(p));

		// Vanilla reference computation.
		float halfW = 0.2F / 2.0F;
		AABB expected = new AABB(10.5 - halfW, 64.25, -3.75 - halfW, 10.5 + halfW, 64.25 + 0.2F, -3.75 + halfW)
			.move(0.1, 0.05, -0.2)
			.move(-0.025, 0.075, 0.125);
		assertEquals((expected.minX + expected.maxX) / 2.0, xField.getDouble(p), 0.0);
		assertEquals(expected.minY, yField.getDouble(p), 0.0);
		assertEquals((expected.minZ + expected.maxZ) / 2.0, zField.getDouble(p), 0.0);

		// Calling getBoundingBox materializes an identical AABB and caches it.
		AABB materialized = p.getBoundingBox();
		assertEquals(expected, materialized);
		assertSame(materialized, p.getBoundingBox());

		// setSize after materialization matches vanilla centering around current box.
		p.setSize(0.4F, 0.5F);
		double expMinX = (expected.minX + expected.maxX - 0.4F) / 2.0;
		double expMinZ = (expected.minZ + expected.maxZ - 0.4F) / 2.0;
		AABB expectedResized = new AABB(expMinX, expected.minY, expMinZ, expMinX + 0.4F, expected.minY + 0.5F, expMinZ + 0.4F);
		assertEquals(expectedResized, p.getBoundingBox());

		// setBoundingBox synchronizes primitive coords and setLocationFromBoundingbox reads them.
		AABB custom = new AABB(1.0, 2.0, 3.0, 5.0, 6.0, 9.0);
		p.setBoundingBox(custom);
		p.setLocationFromBoundingbox();
		assertEquals(3.0, xField.getDouble(p), 0.0);
		assertEquals(2.0, yField.getDouble(p), 0.0);
		assertEquals(6.0, zField.getDouble(p), 0.0);
		assertSame(custom, p.getBoundingBox());
	}
}
