package com.ephemera.render.backend;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * OpenGL pass recycling reinitializes vanilla
 * {@code GlRenderPass} objects in place. Every instance field must be one the park/reinit code
 * handles; a Minecraft update that adds state fails here instead of leaking a previous pass's
 * bindings into the next one.
 */
final class GlRenderPassReinitTest {
	/** {@code GlRenderPassMixin.ephemera$tryParkForReuse} / {@code ephemera$tryReinit}. */
	private static final Map<String, String> GL_RENDER_PASS = new TreeMap<>(Map.ofEntries(
		Map.entry("encoder", "reuse only on the same encoder"),
		Map.entry("device", "reuse only on the same device"),
		Map.entry("hasDepthTexture", "reinit"),
		Map.entry("colorAttachmentCount", "reinit"),
		Map.entry("defaultScissorState", "reinit, detached while parked"),
		Map.entry("scissorState", "disabled on park, set from the default on reinit"),
		Map.entry("pipeline", "cleared"),
		Map.entry("vertexBufferDirty", "initially dirty"),
		Map.entry("indexBuffer", "cleared"),
		Map.entry("indexType", "INT"),
		Map.entry("vertexBuffers", "filled with null on park"),
		Map.entry("uniforms", "cleared on park"),
		Map.entry("samplers", "cleared on park"),
		Map.entry("dirtyUniforms", "cleared on park")
	));

	@Test
	void everyGlRenderPassFieldIsReinitialized() throws Exception {
		assertEquals(GL_RENDER_PASS.keySet(), instanceFields("com.mojang.blaze3d.opengl.GlRenderPass").keySet());
	}

	private static Map<String, Class<?>> instanceFields(String className) throws ClassNotFoundException {
		Map<String, Class<?>> fields = new TreeMap<>();
		for (Field f : Class.forName(className).getDeclaredFields()) {
			if (!Modifier.isStatic(f.getModifiers()) && !f.isSynthetic()) {
				fields.put(f.getName(), f.getType());
			}
		}
		return fields;
	}

	@Test
	void modBindingsReplayWithoutAnIterator() {
		var other = new java.util.ArrayList<String>() {
			@Override public java.util.Iterator<String> iterator() { throw new AssertionError(); }
		};
		other.add("ModTexture");
		other.add("ModUniform");
		var dirty = new com.ephemera.core.render.SmallNameSet(4);
		GlRenderPassPool.replayOtherNames(dirty, other);
		GlRenderPassPool.replayOtherNames(dirty, other);
		assertEquals(java.util.Set.of("ModTexture", "ModUniform"), dirty);
	}
}
