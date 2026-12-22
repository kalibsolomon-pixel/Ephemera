package com.ephemera.mixin;

import net.minecraft.client.gui.Hud;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;

import static org.junit.jupiter.api.Assertions.*;

class SidebarPipelineTest {
	private static ClassNode read(String resource) throws Exception {
		var node = new ClassNode();
		try (var in = Hud.class.getResourceAsStream(resource)) {
			new ClassReader(in).accept(node, 0);
		}
		return node;
	}

	@Test
	void linksOnlyAnIntactVanillaPipeline() throws Exception {
		var target = read("Hud.class");
		assertFalse(SidebarPipeline.link(target));
		var mixin = read("/com/ephemera/mixin/client/gui/HudScoreboardFastMixin.class");
		target.methods.addAll(mixin.methods);
		var sidebar = target.methods.stream().filter(m -> m.name.equals("displayScoreboardSidebar")).findFirst().orElseThrow();
		var limit = java.util.Arrays.stream(sidebar.instructions.toArray())
			.filter(i -> i instanceof LdcInsnNode n && Long.valueOf(15).equals(n.cst))
			.map(i -> (LdcInsnNode) i).findFirst().orElseThrow();
		limit.cst = 30L;
		int before = sidebar.instructions.size();
		assertFalse(SidebarPipeline.link(target));
		assertEquals(before, sidebar.instructions.size());
		limit.cst = 15L;
		assertTrue(SidebarPipeline.link(target));
		assertFalse(SidebarPipeline.link(target));
		int helpers = 0;
		for (var i : sidebar.instructions) {
			if (i instanceof MethodInsnNode call) {
				assertNotEquals("java/util/stream/Stream", call.owner);
				if (call.name.equals("ephemera$sidebarEntries")) helpers++;
			}
		}
		assertEquals(1, helpers);
	}
}
