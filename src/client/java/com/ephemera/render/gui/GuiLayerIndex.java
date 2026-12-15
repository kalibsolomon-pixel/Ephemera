package com.ephemera.render.gui;

import com.ephemera.core.gui.GuiBoundsIndex;
import com.ephemera.core.gui.IndexedRectList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.state.gui.ScreenArea;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * Spatial index over the append-only element lists of a {@code GuiRenderState} layer node, so repeated
 * "does anything in this layer overlap this rectangle" queries stop walking the list and re-reading
 * {@code ScreenRectangle} records. Answers are identical to the vanilla linear scan.
 * <p>
 * Node lists are normally created as {@link IndexedRectList}s (see {@code GuiRenderStateNodeMixin}), which
 * carry their own index and are queried directly via {@link #intersects}. Any other list (a node created
 * before the node mixin applied, or one swapped by another mod) falls back to a per-frame side table
 * with a {@link GuiBoundsIndex} per list that is extended lazily as the list grows.
 */
public final class GuiLayerIndex {
	/** Feeds a list member's bounds into an {@link IndexedRectList}; members without bounds are skipped. */
	public static final IndexedRectList.BoundsSink<ScreenArea> AREA_BOUNDS = (area, index) -> {
		ScreenRectangle bounds = area.bounds();
		if (bounds != null) {
			index.add(bounds.left(), bounds.top(), bounds.right(), bounds.bottom());
		}
	};

	private static final int MIN_INDEXED_SIZE = 8;
	// HUD + inventory frames (gui_pvp_hud) open well over 64 layer nodes; at 64 the overflow allocated
	// fresh IndexedRectList + GuiBoundsIndex arrays every frame.
	private static final int MAX_POOLED_LISTS = 512;
	private static final int MAX_POOLED_RECT_CAPACITY = 256;

	// Render-thread frame-scoped pool for IndexedRectList instances created by GuiRenderState$Node.
	// Eliminates ~70 MB of per-frame GuiBoundsIndex int[] + ArrayList Object[] churn. Flat arrays + int
	// counts: no ArrayList bounds/modCount bookkeeping on the per-node borrow path.
	@SuppressWarnings("unchecked")
	private static final IndexedRectList<ScreenArea>[] FREE_LISTS = new IndexedRectList[MAX_POOLED_LISTS];
	@SuppressWarnings("unchecked")
	private static final IndexedRectList<ScreenArea>[] IN_USE_LISTS = new IndexedRectList[MAX_POOLED_LISTS];
	private static int freeCount;
	private static int inUseCount;
	private static final int MAX_POOLED_GLYPH_LISTS = 256;
	@SuppressWarnings("unchecked")
	private static final ArrayList<Object>[] FREE_GLYPH_LISTS = new ArrayList[MAX_POOLED_GLYPH_LISTS];
	@SuppressWarnings("unchecked")
	private static final ArrayList<Object>[] IN_USE_GLYPH_LISTS = new ArrayList[MAX_POOLED_GLYPH_LISTS];
	private static int freeGlyphCount;
	private static int inUseGlyphCount;
	private static boolean framePoolReady;

	public static IndexedRectList<ScreenArea> borrowList() {
		Minecraft mc = Minecraft.getInstance();
		if (!framePoolReady || mc == null || !mc.isSameThread()) {
			return new IndexedRectList<>(AREA_BOUNDS);
		}
		IndexedRectList<ScreenArea> list;
		if (freeCount > 0) {
			list = FREE_LISTS[--freeCount];
			FREE_LISTS[freeCount] = null;
		} else {
			list = new IndexedRectList<>(AREA_BOUNDS);
		}
		if (inUseCount < MAX_POOLED_LISTS) {
			IN_USE_LISTS[inUseCount++] = list;
		}
		return list;
	}

	@SuppressWarnings("rawtypes")
	public static ArrayList borrowGlyphList() {
		Minecraft mc = Minecraft.getInstance();
		if (!framePoolReady || mc == null || !mc.isSameThread()) {
			return new ArrayList<>(16);
		}
		ArrayList<Object> list;
		if (freeGlyphCount > 0) {
			list = FREE_GLYPH_LISTS[--freeGlyphCount];
			FREE_GLYPH_LISTS[freeGlyphCount] = null;
		} else {
			list = new ArrayList<>(16);
		}
		if (inUseGlyphCount < MAX_POOLED_GLYPH_LISTS) {
			IN_USE_GLYPH_LISTS[inUseGlyphCount++] = list;
		}
		return list;
	}

	/** Called at {@code GuiRenderState.reset()} HEAD to recycle previous frame's layer lists. */
	public static void recycleFrameLists() {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || !mc.isSameThread()) {
			return;
		}
		framePoolReady = true;
		for (int i = inUseCount - 1; i >= 0; i--) {
			IndexedRectList<ScreenArea> list = IN_USE_LISTS[i];
			IN_USE_LISTS[i] = null;
			list.clear();
			if (freeCount < MAX_POOLED_LISTS && list.indexBackingCapacity() <= MAX_POOLED_RECT_CAPACITY) {
				FREE_LISTS[freeCount++] = list;
			}
		}
		inUseCount = 0;
		for (int i = inUseGlyphCount - 1; i >= 0; i--) {
			ArrayList<Object> list = IN_USE_GLYPH_LISTS[i];
			IN_USE_GLYPH_LISTS[i] = null;
			int size = list.size();
			list.clear();
			if (freeGlyphCount < MAX_POOLED_GLYPH_LISTS && size <= MAX_POOLED_RECT_CAPACITY) {
				FREE_GLYPH_LISTS[freeGlyphCount++] = list;
			}
		}
		inUseGlyphCount = 0;
	}

	private final IdentityHashMap<List<?>, Entry> lists = new IdentityHashMap<>();

	public void clear() {
		if (!lists.isEmpty()) {
			lists.clear();
		}
		recycleFrameLists();
	}

	public boolean intersects(ScreenRectangle query, List<? extends ScreenArea> areas) {
		if (areas == null) {
			return false;
		}
		return intersects(query.left(), query.top(), query.right(), query.bottom(), areas);
	}

	public boolean intersects(int left, int top, int right, int bottom, List<? extends ScreenArea> areas) {
		if (areas == null) {
			return false;
		}
		if (areas instanceof IndexedRectList<?> indexed) {
			return indexed.intersectsAny(left, top, right, bottom);
		}
		int size = areas.size();
		if (size < MIN_INDEXED_SIZE) {
			for (int i = 0; i < size; i++) {
				ScreenRectangle bounds = areas.get(i).bounds();
				if (bounds != null && bounds.left() < right && bounds.right() > left
					&& bounds.top() < bottom && bounds.bottom() > top) {
					return true;
				}
			}
			return false;
		}
		Entry entry = lists.get(areas);
		if (entry == null) {
			entry = new Entry();
			lists.put(areas, entry);
		} else if (entry.consumed > size) {
			entry.bounds.clear();
			entry.consumed = 0;
		}
		for (int i = entry.consumed; i < size; i++) {
			ScreenRectangle bounds = areas.get(i).bounds();
			if (bounds != null) {
				entry.bounds.add(bounds.left(), bounds.top(), bounds.right(), bounds.bottom());
			}
		}
		entry.consumed = size;
		return entry.bounds.intersectsAny(left, top, right, bottom);
	}

	private static final class Entry {
		final GuiBoundsIndex bounds = new GuiBoundsIndex();
		int consumed;
	}
}
