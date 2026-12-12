package com.ephemera.mixin.client.gui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import net.minecraft.client.gui.render.DynamicAtlasAllocator;
import net.minecraft.client.gui.render.GuiItemAtlas;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Covers the Wave 9A {@code SlotView} cache in {@link GuiItemAtlasMixin}: a repeated lookup of the
 * same slot returns the same record, while a different texture view, different UVs, a different
 * slot or {@code close()} produce a fresh one. Slots come from a vanilla
 * {@link DynamicAtlasAllocator}; texture views are a proxy on MC 26.3 (an interface) and an
 * uninitialised {@code GlTextureView} on MC 26.2 (an abstract class), compared by identity only.
 */
final class Wave9GuiSlotViewCacheTest {
	private static final int TEXTURE_SIZE = 256;
	private static final int SLOT_SIZE = 64;
	private static final float SCALE = (float) SLOT_SIZE / TEXTURE_SIZE;

	private GuiItemAtlasMixin atlas;
	private DynamicAtlasAllocator<Object> allocator;

	@BeforeEach
	void createAtlas() throws Exception {
		atlas = new GuiItemAtlasMixin() {};
		setInt("textureSize", TEXTURE_SIZE);
		setInt("slotTextureSize", SLOT_SIZE);
		int perRow = TEXTURE_SIZE / SLOT_SIZE;
		allocator = new DynamicAtlasAllocator<>(perRow, perRow);
	}

	private void setInt(String name, int value) throws Exception {
		Field f = GuiItemAtlasMixin.class.getDeclaredField(name);
		f.setAccessible(true);
		f.setInt(atlas, value);
	}

	private static Object newTextureView() throws Exception {
		Class<?> viewType = GuiItemAtlas.SlotView.class.getRecordComponents()[0].getType();
		if (viewType.isInterface()) {
			return Proxy.newProxyInstance(viewType.getClassLoader(), new Class<?>[] {viewType}, (proxy, method, args) -> {
				return switch (method.getName()) {
					case "hashCode" -> System.identityHashCode(proxy);
					case "equals" -> proxy == args[0];
					case "toString" -> "view@" + System.identityHashCode(proxy);
					default -> throw new UnsupportedOperationException(method.getName());
				};
			});
		}
		Field unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
		unsafeField.setAccessible(true);
		Object unsafe = unsafeField.get(null);
		Method allocate = unsafe.getClass().getMethod("allocateInstance", Class.class);
		return allocate.invoke(unsafe, Class.forName("com.mojang.blaze3d.opengl.GlTextureView"));
	}

	private GuiItemAtlas.SlotView lookup(Object view, DynamicAtlasAllocator.Slot slot) throws Exception {
		float u0 = slot.x() * SCALE;
		float v0 = 1.0f - slot.y() * SCALE;
		return lookup(view, u0, v0, u0 + SCALE, v0 - SCALE, slot);
	}

	private GuiItemAtlas.SlotView lookup(Object view, float u0, float v0, float u1, float v1, DynamicAtlasAllocator.Slot slot) throws Exception {
		Field lastSlot = GuiItemAtlasMixin.class.getDeclaredField("ephemera$lastSlot");
		lastSlot.setAccessible(true);
		lastSlot.set(atlas, slot);
		Method m = GuiItemAtlasMixin.class.getDeclaredMethod("ephemera$reuseSlotView",
			Object.class, float.class, float.class, float.class, float.class);
		m.setAccessible(true);
		return (GuiItemAtlas.SlotView) m.invoke(atlas, view, u0, v0, u1, v1);
	}

	private void close() throws Exception {
		Method m = GuiItemAtlasMixin.class.getDeclaredMethod("ephemera$dropSlotViews",
			org.spongepowered.asm.mixin.injection.callback.CallbackInfo.class);
		m.setAccessible(true);
		m.invoke(atlas, (Object) null);
	}

	@Test
	void repeatedLookupReturnsTheSameRecord() throws Exception {
		Object view = newTextureView();
		DynamicAtlasAllocator.Slot slot = allocator.getOrAllocate("stone", false);
		GuiItemAtlas.SlotView first = lookup(view, slot);
		assertSame(view, first.textureView());
		assertEquals(slot.x() * SCALE, first.u0());
		assertEquals(1.0f - slot.y() * SCALE - SCALE, first.v1());
		for (int i = 0; i < 8; i++) {
			assertSame(first, lookup(view, slot));
		}
	}

	@Test
	void eachSlotHasItsOwnRecord() throws Exception {
		Object view = newTextureView();
		DynamicAtlasAllocator.Slot a = allocator.getOrAllocate("a", false);
		DynamicAtlasAllocator.Slot b = allocator.getOrAllocate("b", false);
		GuiItemAtlas.SlotView viewA = lookup(view, a);
		GuiItemAtlas.SlotView viewB = lookup(view, b);
		assertNotSame(viewA, viewB);
		assertSame(viewA, lookup(view, a));
		assertSame(viewB, lookup(view, b));
	}

	@Test
	void textureViewChangeInvalidatesImmediately() throws Exception {
		Object view = newTextureView();
		Object replacement = newTextureView();
		DynamicAtlasAllocator.Slot slot = allocator.getOrAllocate("stone", false);
		GuiItemAtlas.SlotView first = lookup(view, slot);
		GuiItemAtlas.SlotView second = lookup(replacement, slot);
		assertNotSame(first, second);
		assertSame(replacement, second.textureView());
		assertSame(second, lookup(replacement, slot));
	}

	@Test
	void uvChangeInvalidatesImmediately() throws Exception {
		Object view = newTextureView();
		DynamicAtlasAllocator.Slot slot = allocator.getOrAllocate("stone", false);
		GuiItemAtlas.SlotView first = lookup(view, 0.0f, 1.0f, 0.25f, 0.75f, slot);
		GuiItemAtlas.SlotView moved = lookup(view, 0.0f, 1.0f, 0.5f, 0.5f, slot);
		assertNotSame(first, moved);
		assertEquals(0.5f, moved.u1());
		assertEquals(0.5f, moved.v1());
		assertSame(moved, lookup(view, 0.0f, 1.0f, 0.5f, 0.5f, slot));
	}

	@Test
	void closeDropsEveryCachedRecord() throws Exception {
		Object view = newTextureView();
		DynamicAtlasAllocator.Slot slot = allocator.getOrAllocate("stone", false);
		GuiItemAtlas.SlotView first = lookup(view, slot);
		close();
		GuiItemAtlas.SlotView afterClose = lookup(view, slot);
		assertNotSame(first, afterClose);
		assertEquals(first, afterClose);
	}

	@Test
	void unknownAtlasGeometryFallsBackToFreshRecords() throws Exception {
		setInt("slotTextureSize", 0);
		Object view = newTextureView();
		DynamicAtlasAllocator.Slot slot = allocator.getOrAllocate("stone", false);
		assertNotSame(lookup(view, slot), lookup(view, slot));
	}

	@Test
	void missingStashedSlotFallsBackToFreshRecord() throws Exception {
		Object view = newTextureView();
		GuiItemAtlas.SlotView first = lookup(view, 0.0f, 1.0f, 0.25f, 0.75f, null);
		GuiItemAtlas.SlotView second = lookup(view, 0.0f, 1.0f, 0.25f, 0.75f, null);
		assertNotSame(first, second);
		assertEquals(first, second);
	}
}
