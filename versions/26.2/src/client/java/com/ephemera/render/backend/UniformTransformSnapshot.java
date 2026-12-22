package com.ephemera.render.backend;

import java.nio.ByteBuffer;
import net.minecraft.client.renderer.DynamicUniforms.Transform;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.joml.Vector4f;
import org.joml.Vector4fc;

/** Private comparison key for one dynamic uniform ring. Only update it after a successful write. */
public final class UniformTransformSnapshot {
	private final Matrix4f view = new Matrix4f();
	private final Vector4f color = new Vector4f();
	private final Vector3f offset = new Vector3f();
	private final Matrix4f texture = new Matrix4f();
	private final Transform key = new Transform(view, color, offset, texture);

	public Transform capture(Transform uploaded) {
		return capture(uploaded.modelView(), uploaded.colorModulator(), uploaded.modelOffset(), uploaded.textureMatrix());
	}

	public Transform capture(Matrix4fc modelView, Vector4fc tint, Vector3fc translation, Matrix4fc tex) {
		view.set(modelView);
		color.set(tint);
		offset.set(translation);
		texture.set(tex);
		return key;
	}

	public boolean matches(Object last, Matrix4fc modelView, Vector4fc tint, Vector3fc translation, Matrix4fc tex) {
		return last == key && view.equals(modelView) && color.equals(tint)
			&& offset.equals(translation) && texture.equals(tex);
	}

	/** 26.2 std140 order differs from DynamicGpuData in 26.3+. Leave vec3 padding untouched. */
	public static void write(ByteBuffer data, Matrix4fc modelView, Vector4fc tint, Vector3fc translation, Matrix4fc tex) {
		int base = data.position();
		modelView.get(base, data);
		tint.get(base + 64, data);
		translation.get(base + 80, data);
		tex.get(base + 96, data);
		data.position(base + 160);
	}
}
