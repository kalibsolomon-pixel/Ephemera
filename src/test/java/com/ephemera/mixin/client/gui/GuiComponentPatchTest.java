package com.ephemera.mixin.client.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import java.lang.reflect.Field;
import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponentType;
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
		var mixin = new PatchedDataComponentMapMixin() {
			@Override public <T> T get(DataComponentType<? extends T> key) {
				return map.get(key);
			}
		};
		// Bind the shadow fields to the actual map for this Minecraft version. The patch
		// stores Optional values on 26.2 and raw values plus a removal marker on 26.3.
		Field patch = PatchedDataComponentMap.class.getDeclaredField("patch");
		patch.setAccessible(true);
		var read = PatchedDataComponentMapMixin.class.getDeclaredMethod("ephemera$fastGetEmptyPatch",
			DataComponentType.class, Operation.class);
		read.setAccessible(true);
		setShadow(mixin, "prototype", prototype);
		setShadow(mixin, "patch", patch.get(map));
		Operation<Integer> unexpected = args -> { throw new AssertionError("Empty patch should use the prototype"); };
		assertEquals(7, read.invoke(mixin, type, unexpected));

		map.set(type, 42);
		setShadow(mixin, "patch", patch.get(map));
		Operation<Integer> vanilla = args -> map.get(type);
		assertEquals(42, read.invoke(mixin, type, vanilla));
		map.remove(type);
		assertNull(read.invoke(mixin, type, vanilla));
		map.clearPatch();
		assertEquals(7, read.invoke(mixin, type, unexpected));
	}

	private static void setShadow(PatchedDataComponentMapMixin mixin, String field, Object value)
			throws ReflectiveOperationException {
		Field shadow = PatchedDataComponentMapMixin.class.getDeclaredField(field);
		shadow.setAccessible(true);
		shadow.set(mixin, value);
	}
}
