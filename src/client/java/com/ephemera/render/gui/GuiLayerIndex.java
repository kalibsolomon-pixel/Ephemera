package com.ephemera.render.gui;

import com.ephemera.core.gui.IndexedRectList;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.state.gui.ScreenArea;

import java.util.ArrayList;
import java.util.List;

/**
 * Spatial index over the append-only element lists of a {@code GuiRenderState} layer node, so repeated
 * "does anything in this layer overlap this rectangle" queries stop walking the list and re-reading
 * {@code ScreenRectangle} records. Answers are identical to the vanilla linear scan.
 * <p>
 * Node lists are normally created as {@link IndexedRectList}s (see {@code GuiRenderStateNodeMixin}), which
 * carry their own index and are queried directly via {@link #intersects}. Any other list (a node created
 * before the node mixin applied, or one swapped by another mod) is scanned directly. Foreign lists can change
 * without growing.
 */
public final class GuiLayerIndex {
	/** Feeds a list member's bounds into an {@link IndexedRectList}; members without bounds are skipped. */
	public static final IndexedRectList.BoundsSink<ScreenArea> AREA_BOUNDS = (area, index) -> {
		ScreenRectangle bounds = area.bounds();
		if (bounds != null) {
			index.add(bounds.left(), bounds.top(), bounds.right(), bounds.bottom());
		}
	};

	// HUD + inventory frames (gui_pvp_hud) open well over 64 layer nodes and a primary node can
	// hold >256 elements; retaining up to 2048 avoids discarding and 5x-growing the main HUD index
	// on every single frame (~32 KB for the primary node).
	private static final int MAX_POOLED_LISTS = 512;
	static final int MAX_POOLED_RECT_CAPACITY = 2048;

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

	public void clear() {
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
		for (int i = 0; i < size; i++) {
			ScreenRectangle bounds = areas.get(i).bounds();
			if (bounds != null && bounds.left() < right && bounds.right() > left
				&& bounds.top() < bottom && bounds.bottom() > top) {
				return true;
			}
		}
		return false;
	}
}
