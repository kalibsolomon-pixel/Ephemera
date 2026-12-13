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
}
