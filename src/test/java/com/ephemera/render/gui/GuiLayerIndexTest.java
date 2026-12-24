package com.ephemera.render.gui;

import com.ephemera.core.gui.GuiNodeBounds;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.state.gui.ScreenArea;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class GuiLayerIndexTest {
	private static final ScreenArea ICON = () -> new ScreenRectangle(0, 0, 16, 16);

	@Test
	void resettingAnotherGuiKeepsLiveLayersAndGlyphsIntact() {
		var hud = new GuiLayerIndex();
		var menu = new GuiLayerIndex();
		var icons = hud.borrowList();
		var glyphs = hud.borrowGlyphList();
		icons.add(ICON);
		glyphs.add(ICON);

		menu.borrowList().add(ICON);
		menu.borrowGlyphList().add(ICON);
		menu.clear();
		assertNotSame(icons, menu.borrowList());
		assertNotSame(glyphs, menu.borrowGlyphList());
		assertTrue(icons.intersectsAny(3, 3, 4, 4));
		assertSame(ICON, icons.getFirst());
		assertSame(ICON, glyphs.getFirst());

		hud.clear();
		assertSame(icons, hud.borrowList());
		assertSame(glyphs, hud.borrowGlyphList());
		assertTrue(icons.isEmpty());
		assertTrue(glyphs.isEmpty());
		assertFalse(icons.intersectsAny(3, 3, 4, 4));
	}

	@Test
	void hugeOrOverflowLayersNeverDisplaceSmallReusableSlots() {
		var index = new GuiLayerIndex();
		var huge = index.borrowList();
		var hugeGlyphs = index.borrowGlyphList();
		var small = index.borrowList();
		var smallGlyphs = index.borrowGlyphList();
		for (int i = 0; i <= GuiLayerIndex.MAX_POOLED_RECT_CAPACITY; i++) {
			huge.addNoBounds(ICON);
			hugeGlyphs.add(ICON);
		}
		for (int i = 0; i < 600; i++) {
			index.borrowList().add(ICON);
			index.borrowGlyphList().add(ICON);
		}
		index.clear();
		assertNotSame(huge, index.borrowList());
		assertNotSame(hugeGlyphs, index.borrowGlyphList());
		assertSame(small, index.borrowList());
		assertSame(smallGlyphs, index.borrowGlyphList());
	}

	@Test
	void aggregateAndFourIndexesAgreeWithLinearSearch() {
		Random random = new Random(98765);
		var index = new GuiLayerIndex();
		var union = new GuiNodeBounds();
		for (int frame = 0; frame < 100; frame++) {
			var lists = List.of(index.borrowList(), index.borrowList(), index.borrowList(), index.borrowList());
			for (var list : lists) list.track(union);
			index.borrowGlyphList().add(ICON);
			assertTrue(union.excludes(0, 0, 2, 2, null, null, null, null));
			for (int i = 0; i < 80; i++) {
				var list = lists.get(random.nextInt(4));
				if (i % 9 == 0) list.addNoBounds(() -> null);
				else {
					var rect = new ScreenRectangle(random.nextInt(80) - 40, random.nextInt(80) - 40,
						random.nextInt(20) - 5, random.nextInt(20) - 5);
					list.addWithBounds(() -> rect, rect.left(), rect.top(), rect.right(), rect.bottom());
				}
				var q = new ScreenRectangle(random.nextInt(120) - 60, random.nextInt(120) - 60,
					random.nextInt(20) - 5, random.nextInt(20) - 5);
				boolean linear = false;
				boolean indexed = false;
				boolean skip = union.excludes(q.left(), q.top(), q.right(), q.bottom(),
					lists.get(0), lists.get(1), lists.get(2), lists.get(3));
				for (var layer : lists) {
					if (!skip) indexed |= index.intersects(q, layer);
					for (var area : layer) {
						var b = area.bounds();
						linear |= b != null && b.intersects(q);
					}
				}
				assertEquals(linear, indexed);
			}
			index.clear();
			union.reset();
		}
	}

	@Test
	void touchingEdgesAndExternalListChangesRemainConservative() {
		var index = new GuiLayerIndex();
		var list = index.borrowList();
		var union = new GuiNodeBounds();
		list.track(union);
		list.addWithBounds(ICON, 0, 0, 16, 16);
		assertTrue(union.excludes(16, 0, 20, 8, list, null, null, null));
		assertTrue(union.excludes(0, 16, 8, 20, list, null, null, null));
		ScreenArea outside = () -> new ScreenRectangle(32, 32, 8, 8);
		var other = new ArrayList<ScreenArea>(java.util.Collections.nCopies(10, ICON));
		assertFalse(union.excludes(32, 32, 33, 33, list, other, null, null));
		assertFalse(index.intersects(32, 32, 33, 33, other));
		other.set(4, outside);
		assertTrue(index.intersects(32, 32, 33, 33, other));
		list.set(0, outside);
		assertFalse(union.excludes(32, 32, 33, 33, list, null, null, null));
		assertTrue(index.intersects(32, 32, 33, 33, list));
		list.subList(0, 1).set(0, ICON);
		assertFalse(index.intersects(32, 32, 33, 33, list));
		assertTrue(index.intersects(1, 1, 2, 2, list));
	}

	@Test
	void nodePoolReusesAlternatingDepthAndExpiresUnusedLinks() {
		var pool = new GuiNodePool<Object>();
		Object[] chain = new Object[8];
		for (int i = 0; i < chain.length; i++) chain[i] = new Object();
		for (int frame = 0; frame < 1000; frame++) {
			pool.beginRecycle();
			for (int i = 0; i < (frame % 2 == 0 ? 8 : 2); i++) {
				pool.recycle(i == 0 ? null : chain[i - 1], chain[i]);
			}
			for (int i = 0; i < (frame % 2 == 0 ? 2 : 8); i++) {
				assertSame(chain[i], pool.take(i == 0 ? null : chain[i - 1]));
			}
		}
		pool.recycle(chain[0], chain[1]);
		pool.beginRecycle();
		assertNull(pool.take(new Object()));
		pool.beginRecycle();
		assertNull(pool.take(chain[0]));
	}

	@Test
	void recentNodesHavePriorityWithinOneCombinedLimit() {
		var pool = new GuiNodePool<Object>();
		Object parent = new Object();
		pool.recycle(parent, new Object());
		pool.beginRecycle();
		for (int i = 0; i < GuiNodePool.LIMIT; i++) pool.recycle(null, new Object());
		assertNull(pool.take(parent));
		for (int i = 0; i < GuiNodePool.LIMIT; i++) assertNotNull(pool.take(null));
		assertNull(pool.take(null));
		pool.recycle(parent, new Object());
		pool.beginRecycle();
		pool.clear();
		assertNull(pool.take(parent));
	}

	@Test
	void nodePoolSeparatesRootsAndExactParentsAndCapsRetention() {
		var hud = new GuiNodePool<Object>();
		var offscreen = new GuiNodePool<Object>();
		Object first = new String("root"), second = new String("root");
		Object child = new Object(), grandchild = new Object();
		hud.recycle(null, first);
		hud.recycle(first, child);
		hud.recycle(child, grandchild);
		hud.recycle(null, second);
		assertNull(offscreen.take(null));
		assertNull(offscreen.take(first));
		assertSame(first, hud.take(null));
		assertNull(hud.take(second));
		assertSame(second, hud.take(null));
		assertSame(child, hud.take(first));
		assertSame(grandchild, hud.take(child));
		assertNull(hud.take(first));
		for (int i = 0; i < GuiNodePool.LIMIT + 10; i++) hud.recycle(null, new Object());
		hud.recycle(first, child);
		assertNull(hud.take(first));
		for (int i = 0; i < GuiNodePool.LIMIT; i++) assertNotNull(hud.take(null));
		assertNull(hud.take(null));
		hud.recycle(first, child);
		hud.clear();
		assertNull(hud.take(first));
	}

	@Test
	void poolChecksTheRealNodeAndRejectsInjectedFields() throws Exception {
		assertTrue(GuiNodePool.safeLayout(Class.forName("net.minecraft.client.renderer.state.gui.GuiRenderState$Node")));
		class Foreign {
			final Foreign parent = null;
			Foreign up;
			List<?> elementStates, itemStates, textStates, picturesInPictureStates, glyphStates;
			Object modData;
		}
		assertFalse(GuiNodePool.safeLayout(Foreign.class));
	}
}
