package com.ephemera.engine.common;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.block.state.BlockBehaviour;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

final class EntityClassIndexTest {
	private static class Shared {}
	private static class Plain extends Shared {}
	private static class Collidable extends Shared {
		void canBeCollidedWith() {}
	}
	private static class Inherits extends Collidable {}
	private static class Sibling extends Shared {
		void canCollideWith() {}
		void onInsideBlock() {}
	}

	@Test
	void firstEncounterCachesTraversedAncestorsForLaterTypes() throws ReflectiveOperationException {
		var field = EntityClassIndex.class.getDeclaredField("CAN_COLLIDE_OVERRIDE");
		field.setAccessible(true);
		var results = (Map<?, ?>) field.get(null);
		assertFalse(EntityClassIndex.canCollideOverride(Plain.class));
		assertEquals(Boolean.FALSE, results.get(Shared.class));
		assertTrue(EntityClassIndex.canCollideOverride(Inherits.class));
		assertEquals(Boolean.TRUE, results.get(Collidable.class));
		assertFalse(EntityClassIndex.canCollideOverride(Shared.class));
	}

	@Test
	void subclassesCanOverrideEitherHookWithoutAffectingSiblingsOrOtherQueries() {
		assertFalse(EntityClassIndex.canCollideOverride(Plain.class));
		assertTrue(EntityClassIndex.canCollideOverride(Sibling.class));
		assertTrue(EntityClassIndex.canCollideOverride(Inherits.class));
		assertTrue(EntityClassIndex.hasOnInsideBlockOverride(Sibling.class));
		assertFalse(EntityClassIndex.hasOnInsideBlockOverride(Inherits.class));
		assertFalse(EntityClassIndex.canStandOnFluidOverride(Sibling.class));
	}

	@Test
	void vanillaBaseMethodsAreExcluded() {
		assertFalse(EntityClassIndex.canCollideOverride(Entity.class));
		assertFalse(EntityClassIndex.hasOnInsideBlockOverride(Entity.class));
		assertFalse(EntityClassIndex.canStandOnFluidOverride(LivingEntity.class));
		assertFalse(EntityClassIndex.hasEntityInside(BlockBehaviour.class));
	}
}
