package com.ephemera.mixin.client.fastwrite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import it.unimi.dsi.fastutil.ints.Int2ObjectAVLTreeMap;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.renderer.SubmitNodeCollection;
import net.minecraft.client.renderer.feature.phase.FeatureRenderPhase;
import net.minecraft.client.renderer.feature.phase.TranslucentFeatureRenderPhase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Covers Wave 22's {@link SubmitNodeStorageFastMixin} collection pooling: emptied collections
 * removed during {@code drainPhases} are recycled by subsequent {@code order(int)} calls, pool
 * size is capped, and flipping {@code useImprovedTransparency} flushes pooled instances.
 */
final class Wave22SubmitNodeStoragePool263Test {
	private SubmitNodeStorageFastMixin storage;
	private Int2ObjectAVLTreeMap<SubmitNodeCollection> map;

	@BeforeEach
	void setup() throws Exception {
		storage = new SubmitNodeStorageFastMixin() {};
		map = new Int2ObjectAVLTreeMap<>();
		setField("submitsPerOrder", map);
		setField("seeThrough", new TranslucentFeatureRenderPhase());
		setField("useImprovedTransparency", false);
	}

	private void setField(String name, Object value) throws Exception {
		Field f = SubmitNodeStorageFastMixin.class.getDeclaredField(name);
		f.setAccessible(true);
		f.set(storage, value);
	}

	private int poolSize() throws Exception {
		Field f = SubmitNodeStorageFastMixin.class.getDeclaredField("ephemera$poolSize");
		f.setAccessible(true);
		return f.getInt(storage);
	}

	@Test
	void drainPhasesRecyclesEmptyCollectionsAndOrderReusesThem() throws Exception {
		SubmitNodeCollection first = storage.order(0);
		assertSame(first, storage.order(0));

		List<FeatureRenderPhase<?>> drained = new ArrayList<>();
		storage.drainPhases(drained::add);
		assertTrue(drained.isEmpty());
		assertTrue(map.isEmpty());
		assertEquals(1, poolSize());

		SubmitNodeCollection recycled = storage.order(0);
		assertSame(first, recycled);
		assertEquals(0, poolSize());
	}

	@Test
	void poolIsBoundedAndClearedWhenTransparencyModeChanges() throws Exception {
		for (int i = 0; i < 12; i++) {
			storage.order(i);
		}
		storage.drainPhases(p -> {});
		assertTrue(map.isEmpty());
		assertEquals(8, poolSize());

		Method onChange = SubmitNodeStorageFastMixin.class.getDeclaredMethod(
			"ephemera$clearPoolOnTransparencyChange", boolean.class, CallbackInfo.class);
		onChange.setAccessible(true);
		// Same value: pool stays intact.
		onChange.invoke(storage, false, null);
		assertEquals(8, poolSize());

		// Flipped value: pool is flushed so stale transparency-mode collections are never reused.
		SubmitNodeCollection before = storage.order(0);
		storage.drainPhases(p -> {});
		assertEquals(8, poolSize());
		onChange.invoke(storage, true, null);
		assertEquals(0, poolSize());
		setField("useImprovedTransparency", true);
		SubmitNodeCollection after = storage.order(0);
		assertNotSame(before, after);
	}
}
