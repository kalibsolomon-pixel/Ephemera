package com.ephemera.render.backend;

import net.minecraft.client.renderer.DynamicUniforms.Transform;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.*;

class UniformTransformSnapshotsTest {
	private static ByteBuffer bytes(Transform value) {
		ByteBuffer data = ByteBuffer.allocateDirect(160).order(ByteOrder.nativeOrder());
		value.write(data);
		return data.clear();
	}

	@Test
	void eachComponentInvalidatesIndependentlyAndEqualCopiesStillHit() {
		var cache = new UniformTransformSnapshot();
		var view = new Matrix4f();
		var color = new Vector4f(1);
		var offset = new Vector3f();
		var texture = new Matrix4f();
		var draw = new Transform(view, color, offset, texture);
		var last = cache.capture(draw);
		assertEquals(last, new Transform(new Matrix4f(), new Vector4f(1), new Vector3f(), new Matrix4f()));
		for (int i = 0; i < 100; i++) {
			switch (i % 4) {
				case 0 -> view.translate(0.5f, -2.0f, 0.0f);
				case 1 -> color.x *= 0.75f;
				case 2 -> offset.y += 0.125f;
				case 3 -> texture.rotateZ(-0.0625f);
			}
			assertNotEquals(last, draw);
			assertSame(last, cache.capture(draw));
			assertEquals(draw, last);
			assertEquals(bytes(draw), bytes(last));
		}
	}

	@Test
	void mutatingCallerValuesAfterUploadMustNotMakeTheNextDrawLookUnchanged() {
		Matrix4f view = new Matrix4f().rotateY(0.2f);
		Vector4f color = new Vector4f(1);
		Vector3f offset = new Vector3f();
		Matrix4f texture = new Matrix4f();
		var cache = new UniformTransformSnapshot();
		Transform last = cache.capture(new Transform(view, color, offset, texture));
		ByteBuffer uploaded = bytes(last);
		view.translate(1, 2, 3);
		color.w = 0.25f;
		offset.x = -0.375f;
		texture.rotateZ(0.5f);
		Transform next = new Transform(view, color, offset, texture);
		assertNotEquals(uploaded, bytes(next));
		assertNotEquals(last, next, "Different GPU bytes must miss the last-uniform cache");
		assertEquals(uploaded, bytes(last));
		assertSame(last, cache.capture(next));
		assertEquals(next, last);
		assertEquals(bytes(next), bytes(last));
	}

	@Test
	void directWritesMatchVanillaIncludingPaddingAndPosition() {
		var view = new Matrix4f().rotateXYZ(1, 2, 3).translate(4, 5, 6);
		var tint = new Vector4f(0.5f, 0.6f, 0.7f, 0.8f);
		var offset = new Vector3f(-2, 3, 4);
		var texture = new Matrix4f().scale(2).rotateY(1);
		var expected = ByteBuffer.allocateDirect(224).order(ByteOrder.nativeOrder());
		var actual = ByteBuffer.allocateDirect(224).order(ByteOrder.nativeOrder());
		for (int i = 0; i < 224; i++) {
			expected.put(i, (byte) 0x5a);
			actual.put(i, (byte) 0x5a);
		}
		new Transform(view, tint, offset, texture).write(expected.position(32));
		UniformTransformSnapshot.write(actual.position(32), view, tint, offset, texture);
		assertEquals(expected.position(), actual.position());
		assertEquals(expected.clear(), actual.clear());
	}

	@Test
	void cacheHitsRequireTheLastSuccessfulUploadInThisRing() {
		var cache = new UniformTransformSnapshot();
		var view = new Matrix4f();
		var tint = new Vector4f(1);
		var offset = new Vector3f();
		var texture = new Matrix4f();
		var key = cache.capture(view, tint, offset, texture);
		assertTrue(cache.matches(key, new Matrix4f(view), tint, offset, texture));
		assertFalse(cache.matches(null, view, tint, offset, texture));
		assertFalse(cache.matches(new Object(), view, tint, offset, texture));
		view.translate(4, 3, 2);
		assertFalse(cache.matches(key, view, tint, offset, texture));
		assertTrue(cache.matches(key, new Matrix4f(), tint, offset, texture));
		assertSame(key, cache.capture(view, tint, offset, texture));
		assertTrue(cache.matches(key, view, tint, offset, texture));
	}

	@Test
	void vanillaRotationAndResizeBothClearTheComparisonKeyAndBlockCursor() throws Exception {
		var type = new org.objectweb.asm.tree.ClassNode();
		try (var in = Transform.class.getResourceAsStream("DynamicUniformStorage.class")) {
			new org.objectweb.asm.ClassReader(in).accept(type, org.objectweb.asm.ClassReader.SKIP_DEBUG);
		}
		for (String name : new String[] {"endFrame", "resizeBuffers"}) {
			var method = type.methods.stream().filter(m -> m.name.equals(name)).findFirst().orElseThrow();
			var stores = new java.util.HashMap<String, Integer>();
			for (var insn : method.instructions) {
				if (insn instanceof org.objectweb.asm.tree.FieldInsnNode field
						&& field.getOpcode() == org.objectweb.asm.Opcodes.PUTFIELD) {
					stores.put(field.name, field.getPrevious().getOpcode());
				}
			}
			assertEquals(org.objectweb.asm.Opcodes.ACONST_NULL, stores.get("lastUniform"));
			assertEquals(org.objectweb.asm.Opcodes.ICONST_0, stores.get("nextBlock"));
		}
	}
}
