package com.ephemera.mixin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ephemera.core.config.EphemeraConfig;
import org.junit.jupiter.api.Test;

class GuiItemMixinCompatibilityTest {
	private static final String MAP = "PatchedDataComponentMapMixin";
	private static final String DURABILITY = "ItemStackDurabilityFastMixin";

	@Test
	void durabilityYieldsWithItsComponentCache() {
		var plugin = new EphemeraClientMixinPlugin();
		plugin.onLoad("com.ephemera.mixin.client");
		assertEquals(plugin.yieldRules.get(MAP), plugin.yieldRules.get(DURABILITY));
	}

	@Test
	void guiQuadWritersYieldWithTheBufferWriter() {
		var plugin = new EphemeraClientMixinPlugin();
		plugin.onLoad("com.ephemera.mixin.client");
		var cfg = new EphemeraConfig();
		cfg.backendGlDispatchCache = false;
		cfg.backendVulkanDispatchCache = false;
		for (String name : new String[] {"BlitRenderStateFastWriteMixin", "ColoredRectangleRenderStateFastWriteMixin"}) {
			assertEquals(plugin.yieldRules.get("BufferBuilderFastWriteMixin"), plugin.yieldRules.get(name), name);
			assertFalse(plugin.isConfigEnabled(name, cfg), name);
		}
	}

	@Test
	void disablingTheComponentCacheAlsoDisablesDurability() {
		String key = "ephemera.mixin.disable";
		String saved = System.setProperty(key, MAP);
		EphemeraClientMixinPlugin plugin;
		try {
			plugin = new EphemeraClientMixinPlugin();
		} finally {
			if (saved == null) System.clearProperty(key);
			else System.setProperty(key, saved);
		}
		assertFalse(plugin.shouldApplyMixin("net.minecraft.world.item.ItemStack",
			"com.ephemera.mixin.client.gui." + DURABILITY));
	}

	@Test
	void modelReloadStillInvalidatesGuiItemsWithMemoryOptionsOff() {
		var cfg = new EphemeraConfig();
		cfg.memoryLeakGuard = false;
		cfg.memoryDeduplicateModels = false;
		cfg.guiAnimatedItemBaking = true;
		assertTrue(new EphemeraClientMixinPlugin().isConfigEnabled("ModelManagerReloadMixin", cfg));
	}

	@Test
	void particleStorageAccessorMatchesFastWriteYieldAndConfigRules() {
		var plugin = new EphemeraClientMixinPlugin();
		plugin.onLoad("com.ephemera.mixin.client");
		assertEquals(
			plugin.yieldRules.get("QuadParticleFastWriteMixin"),
			plugin.yieldRules.get("QuadParticleStorageAccess")
		);
		var cfg = new EphemeraConfig();
		cfg.backendGlDispatchCache = false;
		cfg.backendVulkanDispatchCache = false;
		assertFalse(plugin.isConfigEnabled("QuadParticleStorageAccess", cfg));
	}

	@Test
	void stagedDrawPoolMixinsMatchDrawMixinYieldAndConfigRules() {
		var plugin = new EphemeraClientMixinPlugin();
		plugin.onLoad("com.ephemera.mixin.client");
		var cfg = new EphemeraConfig();
		cfg.backendGlDispatchCache = false;
		cfg.backendVulkanModernGpu = false;
		for (String name : new String[] {"StagedVertexBufferDrawPoolMixin", "StagedVertexBufferDrawVersionedMixin"}) {
			assertEquals(plugin.yieldRules.get("StagedVertexBufferDrawMixin"), plugin.yieldRules.get(name), name);
			assertFalse(plugin.isConfigEnabled(name, cfg), name);
		}
	}
}
