package com.ephemera.visuals;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.Arrays;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Item-side dynamic light rules shared by entity dynamic lights and the held-item world light:
 * glow berries and glow lichen emit even though their default block states do not, and there is
 * exactly one underwater-safe list.
 */
final class DynamicLightItemEmissionTest {
	@BeforeAll
	static void bootstrap() {
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
	}

	@Test
	void glowBerriesAndGlowLichenEmitLikeTheirPlacedBlocks() {
		assertEquals(14, DynamicLightTracker.itemLightForItem(Items.GLOW_BERRIES));
		assertEquals(7, DynamicLightTracker.itemLightForItem(Items.GLOW_LICHEN));
		// Existing emitters are unchanged.
		assertEquals(14, DynamicLightTracker.itemLightForItem(Items.TORCH));
		assertEquals(15, DynamicLightTracker.itemLightForItem(Items.LANTERN));
		assertEquals(15, DynamicLightTracker.itemLightForItem(Items.LAVA_BUCKET));
		assertEquals(5, DynamicLightTracker.itemLightForItem(Items.GLOW_ITEM_FRAME));
		assertEquals(0, DynamicLightTracker.itemLightForItem(Items.STONE));
		assertEquals(0, DynamicLightTracker.itemLightForItem(null));
	}

	@Test
	void waterSafeListCoversUnderwaterEmitters() {
		for (Item item : new Item[] {
			Items.SEA_LANTERN, Items.GLOWSTONE, Items.SHROOMLIGHT, Items.JACK_O_LANTERN, Items.CONDUIT,
			Items.OCHRE_FROGLIGHT, Items.VERDANT_FROGLIGHT, Items.PEARLESCENT_FROGLIGHT, Items.MAGMA_BLOCK,
			Items.BEACON, Items.END_ROD, Items.GLOW_BERRIES, Items.GLOW_LICHEN, Items.SEA_PICKLE,
			Items.AMETHYST_CLUSTER, Items.CRYING_OBSIDIAN, Items.ENCHANTING_TABLE, Items.ENDER_CHEST
		}) {
			assertTrue(DynamicLightTracker.isWaterSafeLight(item), item.toString());
		}
		for (Item item : new Item[] {Items.TORCH, Items.SOUL_TORCH, Items.LANTERN, Items.LAVA_BUCKET, Items.CAMPFIRE}) {
			assertFalse(DynamicLightTracker.isWaterSafeLight(item), item.toString());
		}
	}

	@Test
	void heldWorldLightHasNoSeparateWaterSafeList() {
		Method[] methods = HeldWorldLightTracker.class.getDeclaredMethods();
		assertFalse(Arrays.stream(methods).anyMatch(m -> m.getName().equals("isWaterSafeLight")),
			"HeldWorldLightTracker must share DynamicLightTracker.isWaterSafeLight");
	}
}
