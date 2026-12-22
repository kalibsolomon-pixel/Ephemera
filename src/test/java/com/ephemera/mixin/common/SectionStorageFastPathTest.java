package com.ephemera.mixin.common;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Modifier;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ZeroBitStorage;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class SectionStorageFastPathTest {
	@Test
	void zeroBitWritesKeepVanillaIndexAndValueErrors() throws Throwable {
		var method = PalettedContainerFastMixin.class.getDeclaredMethod("ephemera$replaceId", BitStorage.class, int.class, int.class);
		assertTrue(Modifier.isPrivate(method.getModifiers()), "Mixin rejects non-private static helpers");
		method.setAccessible(true);
		var replace = MethodHandles.lookup().unreflect(method);
		for (int size : new int[]{64, 4096}) {
			var zero = new ZeroBitStorage(size);
			for (int index : new int[]{-1, 0, size - 1, size}) {
				for (int id : new int[]{-1, 0, 1}) {
					if (id == 0 && index >= 0 && index < size) {
						assertEquals(zero.getAndSet(index, id), (int) replace.invoke(zero, index, id));
					} else {
						var expected = assertThrows(RuntimeException.class, () -> zero.getAndSet(index, id));
						var actual = assertThrows(expected.getClass(), () -> replace.invoke(zero, index, id));
						assertEquals(expected.getMessage(), actual.getMessage());
					}
				}
			}
		}
		var mixed = new SimpleBitStorage(5, 64);
		assertEquals(0, (int) replace.invoke(mixed, 42, 9));
		assertEquals(9, (int) replace.invoke(mixed, 42, 0));
	}

	@Test
	void bulkSectionMapStartsSmallAndGrowsWithoutLosingSections() throws Exception {
		var method = BulkSectionAccessFastMixin.class.getDeclaredMethod("ephemera$smallSectionMap");
		method.setAccessible(true);
		@SuppressWarnings("unchecked")
		var map = (Long2ObjectOpenHashMap<Object>) method.invoke(new BulkSectionAccessFastMixin() {});
		var capacity = Long2ObjectOpenHashMap.class.getDeclaredField("n");
		capacity.setAccessible(true);
		assertEquals(capacity.getInt(new Long2ObjectOpenHashMap<>(2)), capacity.getInt(map));
		for (int i = 0; i < 40; i++) map.put((long) i << 32, new Object());
		assertEquals(40, map.size());
		assertEquals(40, map.values().stream().distinct().count());
	}
}
