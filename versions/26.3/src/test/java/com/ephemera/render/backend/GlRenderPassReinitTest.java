package com.ephemera.render.backend;

import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Every mutable binding and attachment must be covered by the private backend reset. */
final class GlRenderPassReinitTest {
	@Test
	void everyGlRenderPassFieldIsReinitialized() throws Exception {
		var expected = new HashSet<>(Set.of("encoder", "device", "defaultScissorState", "scissorState",
			"scissorStateDirty", "pipeline", "vertexBuffers", "vertexBufferDirty", "indexBuffer", "indexType",
			"indexBufferDirty", "uniforms", "dirtyUniforms", "anyUniformDirty", "pushConstants", "pushConstantsDirty"));
		var actual = new HashSet<String>();
		for (var field : Class.forName("com.mojang.renderpearl.backend.opengl.GlRenderPass").getDeclaredFields()) {
			if (!Modifier.isStatic(field.getModifiers()) && !field.isSynthetic()) actual.add(field.getName());
		}
		if (actual.contains("renderPassLayout")) {
			expected.add("renderPassLayout");
			expected.add("currentSubpass");
		} else {
			expected.add("colorAttachmentCount");
		}
		assertEquals(expected, actual);
	}
}
