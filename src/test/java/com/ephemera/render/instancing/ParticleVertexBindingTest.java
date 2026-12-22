package com.ephemera.render.instancing;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ParticleVertexBindingTest {
	// Inspect the compiled version-specific path without initializing a GPU device.
	@Test
	void cpuDrawFollowedByAttributeLessDrawClearsTheStaleGlSlice() throws Exception {
		ClassNode node = new ClassNode();
		try (var in = InstancedGpu.class.getResourceAsStream("InstancedGpu.class")) {
			new ClassReader(in).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		}
		var method = node.methods.stream().filter(m -> m.name.equals("drawParticleLayers")).findFirst().orElseThrow();
		boolean directTraversal = false;
		boolean bound = false, cpuDraw = false, cleared = false, gpuDraw = false;
		for (AbstractInsnNode insn : method.instructions) {
			if (!(insn instanceof MethodInsnNode call)) continue;
			if (call.name.equals("forEach") && call.owner.equals("java/util/Map")) directTraversal = true;
			assertTrue(!call.name.equals("entrySet") && !call.name.equals("iterator"));
			if (call.name.equals("setVertexBuffer")) {
				var value = call.getPrevious();
				if (value.getOpcode() == Opcodes.ACONST_NULL) {
					assertEquals(Opcodes.ICONST_0, value.getPrevious().getOpcode());
					cleared = cpuDraw;
				} else {
					bound = true;
					cleared = false;
				}
			}
			if (call.name.equals("drawIndexed")) {
				if (cleared) gpuDraw = true;
				else if (bound) cpuDraw = true;
			}
		}
		assertTrue(directTraversal);
		assertTrue(gpuDraw, "GL would dereference a null VertexFormat for the CPU layer's slot 0");
	}
}
