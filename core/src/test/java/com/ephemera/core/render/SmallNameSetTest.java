package com.ephemera.core.render;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SmallNameSetTest {
	@Test
	void maskUnionAndIteratorRemovalPreserveUnknownBindings() {
		SmallNameSet dirty = new SmallNameSet(8);
		long registered = SmallNameSet.bit(new String("Sampler0")) | SmallNameSet.bit("Projection")
			| SmallNameSet.bit("EphemeraParticleRecords");
		assertEquals(3, Long.bitCount(registered));
		assertEquals(0, SmallNameSet.bit("Custom"));
		dirty.add("Custom");
		dirty.addMask(registered);
		dirty.addMask(registered);
		assertEquals(Set.of("Sampler0", "Projection", "EphemeraParticleRecords", "Custom"), dirty);
		dirty.removeIf(name -> !name.equals("Projection"));
		assertEquals(Set.of("Projection"), dirty);
		dirty.clear();
		dirty.addMask(registered & ~SmallNameSet.bit("Sampler0"));
		assertEquals(Set.of("Projection", "EphemeraParticleRecords"), dirty);
	}

	@Test
	void inlineFastPathHandlesDuplicatesNonInternedNullRemoveAndClear() {
		SmallNameSet set = new SmallNameSet(24);
		assertTrue(set.isEmpty());
		assertTrue(set.add("DynamicTransforms"));
		assertFalse(set.add("DynamicTransforms"));
		assertFalse(set.add(new String("DynamicTransforms")));
		assertTrue(set.add("Fog"));
		assertTrue(set.add(null));
		assertFalse(set.add(null));
		assertEquals(3, set.size());
		assertTrue(set.contains(new String("Fog")));
		assertTrue(set.contains(null));
		assertFalse(set.contains(123));

		List<String> seen = new ArrayList<>();
		set.forEach(seen::add);
		assertEquals(Set.of("DynamicTransforms", "Fog"), new HashSet<>(seen.stream().filter(s -> s != null).toList()));
		assertTrue(seen.contains(null));

		assertTrue(set.remove(new String("Fog")));
		assertFalse(set.remove("Fog"));
		assertEquals(2, set.size());

		Iterator<String> it = set.iterator();
		while (it.hasNext()) {
			if (it.next() == null) {
				it.remove();
			}
		}
		assertEquals(1, set.size());
		assertTrue(set.contains("DynamicTransforms"));

		set.accept("Projection", new Object());
		assertEquals(2, set.size());
		assertTrue(set.contains("Projection"));

		set.clear();
		assertTrue(set.isEmpty());
		assertEquals(0, set.size());
		assertFalse(set.contains("DynamicTransforms"));
	}

	@Test
	void spillsCleanlyPastInlineLimitAndReturnsToInlineAfterClear() {
		SmallNameSet set = new SmallNameSet(8);
		for (int i = 0; i < 32; i++) {
			assertTrue(set.add("Uniform" + i));
		}
		assertEquals(32, set.size());
		for (int i = 0; i < 32; i++) {
			assertFalse(set.add(new String("Uniform" + i)));
			assertTrue(set.contains("Uniform" + i));
		}
		assertTrue(set.remove("Uniform17"));
		assertEquals(31, set.size());
		assertFalse(set.contains("Uniform17"));

		set.clear();
		assertTrue(set.isEmpty());
		assertTrue(set.add("Sampler0"));
		assertEquals(1, set.size());
		assertTrue(set.contains("Sampler0"));
	}

	@Test
	void allVanillaAndInstancedBindingsHaveDistinctBits() {
		var names = Set.of(
			"BitsConfig", "BlitConfig", "BlurConfig", "BlurSampler", "ChunkSection",
			"CloudFaces", "CloudInfo", "CloudsDepthSampler", "CloudsSampler", "ColorConfig",
			"CurrentSprite", "DissolveMaskSampler", "DynamicTransforms", "Fog", "Globals",
			"InSampler", "InvertConfig", "ItemEntityDepthSampler", "ItemEntitySampler", "Lighting",
			"LightmapInfo", "MainDepthSampler", "MainSampler", "NextSprite", "ParticlesDepthSampler",
			"ParticlesSampler", "Projection", "RotScaleConfig", "Sampler0", "Sampler1",
			"Sampler2", "SamplerInfo", "SpiderConfig", "Sprite", "SpriteAnimationInfo",
			"TranslucentDepthSampler", "TranslucentSampler", "WeatherDepthSampler", "WeatherSampler", "EphemeraInstanceInfo",
			"EphemeraInstances", "EphemeraParticleInfo", "EphemeraParticleRecords", "EphemeraParticleIndices");
		long mask = 0;
		for (String name : names) mask |= SmallNameSet.bit(new String(name));
		assertEquals(44, Long.bitCount(mask));
		var dirty = new SmallNameSet(8);
		dirty.addMask(mask);
		assertEquals(names, dirty);
		assertFalse(dirty.mayIntersect(~mask));
	}
}
