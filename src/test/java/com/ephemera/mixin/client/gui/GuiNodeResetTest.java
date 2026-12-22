package com.ephemera.mixin.client.gui;

import com.ephemera.render.gui.GuiLayerIndex;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class GuiNodeResetTest {
	@Test
	void glyphOnlyNodeNeverIntersectsAndResetDetachesEveryList() {
		var node = new GuiRenderStateNodeMixin() {};
		var index = new GuiLayerIndex();
		node.ephemera$bindLayerIndex(index);
		node.glyphStates = new ArrayList<>();
		node.glyphStates.add(null);
		assertFalse(node.ephemera$intersectsNode(-1, -1, 1, 1, index));
		node.elementStates = new ArrayList<>();
		node.itemStates = new ArrayList<>();
		node.textStates = new ArrayList<>();
		node.picturesInPictureStates = new ArrayList<>();
		node.ephemera$resetNode();
		assertNull(node.ephemera$up());
		assertNull(node.ephemera$elementStates());
		assertNull(node.ephemera$itemStates());
		assertNull(node.ephemera$textStates());
		assertNull(node.ephemera$picturesInPictureStates());
		assertNull(node.ephemera$glyphStates());
	}
}
