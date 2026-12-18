package com.ephemera.render.gui;

import com.ephemera.core.gui.GuiBoundsIndex;
import com.ephemera.core.gui.IndexedRectList;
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

	private static final int MAX_POOLED_GLYPH_LISTS = 256;

	// A reset belongs to one GuiRenderState. Offscreen renders and overlays can reset
	// while the HUD still holds its lists, so never share in-use slots between states.
	// Reuse the same slots in frame order without shuffling references between stacks.
	private final ArrayList<IndexedRectList<ScreenArea>> layers = new ArrayList<>();
	private final ArrayList<ArrayList<Object>> glyphLayers = new ArrayList<>();
	private int usedLayers;
	private int usedGlyphLayers;

	public IndexedRectList<ScreenArea> borrowList() {
		if (usedLayers == MAX_POOLED_LISTS) {
			return new IndexedRectList<>(AREA_BOUNDS);
		}
		int slot = usedLayers++;
		if (slot == layers.size()) {
			layers.add(new IndexedRectList<>(AREA_BOUNDS));
		}
		IndexedRectList<ScreenArea> list = layers.get(slot);
		if (list == null) {
			list = new IndexedRectList<>(AREA_BOUNDS);
			layers.set(slot, list);
		}
		return list;
	}

	public ArrayList<Object> borrowGlyphList() {
		if (usedGlyphLayers == MAX_POOLED_GLYPH_LISTS) {
			return new ArrayList<>(16);
		}
		int slot = usedGlyphLayers++;
		if (slot == glyphLayers.size()) {
			glyphLayers.add(new ArrayList<>(16));
		}
		ArrayList<Object> list = glyphLayers.get(slot);
		if (list == null) {
			list = new ArrayList<>(16);
			glyphLayers.set(slot, list);
		}
		return list;
	}

	private void recycleFrameLists() {
		for (int i = 0; i < usedLayers; i++) {
			IndexedRectList<ScreenArea> list = layers.get(i);
			if (list.size() > MAX_POOLED_RECT_CAPACITY || list.indexBackingCapacity() > MAX_POOLED_RECT_CAPACITY) {
				layers.set(i, null);
			} else {
				list.clear();
			}
		}
		usedLayers = 0;
		for (int i = 0; i < usedGlyphLayers; i++) {
			ArrayList<Object> list = glyphLayers.get(i);
			if (list.size() > MAX_POOLED_RECT_CAPACITY) {
				glyphLayers.set(i, null);
			} else {
				list.clear();
			}
		}
		usedGlyphLayers = 0;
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
