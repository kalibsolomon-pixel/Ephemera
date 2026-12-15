package com.ephemera.mixin.client.gui;

import it.unimi.dsi.fastutil.Hash;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenCustomHashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.CreativeModeTabs;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CreativeTabCapacityTest {
	@Test
	void fillsTabsWithoutRehashingExistingStacks() {
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
		var mixin = new CreativeTabCapacityMixin() {};
		var strategy = new Hash.Strategy<Integer>() {
			@Override public int hashCode(Integer value) { return Objects.hashCode(value); }
			@Override public boolean equals(Integer a, Integer b) { return Objects.equals(a, b); }
		};
		for (var tab : List.of(CreativeModeTabs.getDefaultTab(), CreativeModeTabs.searchTab())) {
			var set = new ObjectLinkedOpenCustomHashSet<Integer>(strategy) {
				@Override protected void rehash(int capacity) {
					assertTrue(isEmpty(), "Rehashing already inserted stacks on inventory open");
					super.rehash(capacity);
				}
			};
			assertSame(set, mixin.ephemera$reserveTabItems(set, tab));
			int count = tab == CreativeModeTabs.searchTab() ? 2000 : 160;
			for (int i = 0; i < count; i++) {
				assertTrue(set.add(i));
			}
			assertFalse(set.add(set.first()));
			assertEquals(count, set.size());
		}
		var foreign = new LinkedHashSet<Integer>();
		assertSame(foreign, mixin.ephemera$reserveTabItems(foreign, CreativeModeTabs.searchTab()));
	}
}
