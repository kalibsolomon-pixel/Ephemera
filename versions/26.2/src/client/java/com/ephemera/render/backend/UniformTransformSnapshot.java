package com.ephemera.render.backend;

import net.minecraft.client.renderer.DynamicUniforms.Transform;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;

/** Private comparison key for one dynamic uniform ring. Only update it after a successful write. */
public final class UniformTransformSnapshot {
	private final Matrix4f view = new Matrix4f();
	private final Vector4f color = new Vector4f();
	private final Vector3f offset = new Vector3f();
	private final Matrix4f texture = new Matrix4f();
	private final Transform key = new Transform(view, color, offset, texture);

	public Transform capture(Transform uploaded) {
		view.set(uploaded.modelView());
		color.set(uploaded.colorModulator());
		offset.set(uploaded.modelOffset());
		texture.set(uploaded.textureMatrix());
		return key;
	}
}
