package com.ephemera.render.culling;

import net.minecraft.client.renderer.entity.state.ArmedEntityRenderState;
import net.minecraft.client.renderer.entity.state.ArmorStandRenderState;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.renderer.entity.state.PigRenderState;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SharedEmptyItemRenderStateTest {

	private static final class ModdedLivingRenderState extends LivingEntityRenderState {
	}

	private static final class ModdedArmorStandRenderState extends ArmorStandRenderState {
	}

	@Test
	void sharesEmptyInstanceOnlyForVanillaNonArmorStandStates() {
		assertTrue(SharedEmptyItemRenderState.INSTANCE.isEmpty());
		assertTrue(SharedEmptyItemRenderState.canShare(LivingEntityRenderState.class));
		assertTrue(SharedEmptyItemRenderState.canShare(PigRenderState.class));
		assertTrue(SharedEmptyItemRenderState.canShare(ArmedEntityRenderState.class));
		assertSame(SharedEmptyItemRenderState.INSTANCE, SharedEmptyItemRenderState.sharedOrNew(PigRenderState.class));

		assertFalse(SharedEmptyItemRenderState.canShare(ArmorStandRenderState.class));
		assertFalse(SharedEmptyItemRenderState.canShare(ModdedArmorStandRenderState.class));
		assertFalse(SharedEmptyItemRenderState.canShare(ModdedLivingRenderState.class));

		ItemStackRenderState stand1 = SharedEmptyItemRenderState.sharedOrNew(ArmorStandRenderState.class);
		ItemStackRenderState stand2 = SharedEmptyItemRenderState.sharedOrNew(ArmorStandRenderState.class);
		assertNotSame(SharedEmptyItemRenderState.INSTANCE, stand1);
		assertNotSame(stand1, stand2);

		ItemStackRenderState modded = SharedEmptyItemRenderState.sharedOrNew(ModdedLivingRenderState.class);
		assertNotSame(SharedEmptyItemRenderState.INSTANCE, modded);
	}
}
