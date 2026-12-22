package com.ephemera.mixin.client.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import java.lang.reflect.Field;
import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.component.PatchedDataComponentMap;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class GuiComponentPatchTest {
	@BeforeAll
	static void bootstrap() {
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
	}

	@Test
	void readsTheNativePatchFormatIncludingRemovedComponents() throws ReflectiveOperationException {
		var type = DataComponents.DAMAGE;
		var prototype = DataComponentMap.builder().set(type, 7).build();
		var map = new PatchedDataComponentMap(prototype);
		Field patch = PatchedDataComponentMap.class.getDeclaredField("patch");
		patch.setAccessible(true);
		var read = DataComponentPatchMixin.class.getDeclaredMethod("ephemera$lookup", Reference2ObjectMap.class, Object.class);
		read.setAccessible(true);
		assertNull(read.invoke(null, patch.get(map), type));
		assertEquals(7, map.get(type));
		map.set(type, 42);
		assertEquals(((Reference2ObjectMap<?, ?>) patch.get(map)).get(type), read.invoke(null, patch.get(map), type));
		assertEquals(42, map.get(type));
		map.remove(type);
		// Removal is a non-null sentinel in every version. Only vanilla decodes it.
		org.junit.jupiter.api.Assertions.assertSame(((Reference2ObjectMap<?, ?>) patch.get(map)).get(type),
			read.invoke(null, patch.get(map), type));
		assertNull(map.get(type));
		map.clearPatch();
		assertNull(read.invoke(null, patch.get(map), type));
		assertEquals(7, map.get(type));
	}
}
