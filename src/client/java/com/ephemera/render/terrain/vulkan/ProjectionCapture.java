package com.ephemera.render.terrain.vulkan;

import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.jspecify.annotations.Nullable;

/**
 * The matrix last written into each projection uniform buffer. The level pass binds a projection
 * that adds view bobbing and screen effects to the camera's own matrix, so the mesh terrain
 * engine looks up the bound buffer here to build an {@code Mvp} that matches every other draw.
 * Render thread only.
 */
public final class ProjectionCapture {
	private static final int SLOTS = 4;
	private static final Object[] SLICES = new Object[SLOTS];
	private static final Matrix4f[] MATRICES = new Matrix4f[SLOTS];
	private static int next;

	static {
		for (int i = 0; i < SLOTS; i++) {
			MATRICES[i] = new Matrix4f();
		}
	}

	private ProjectionCapture() {}

	/** Called when {@code slice} is about to hold {@code matrix}. */
	public static void record(Object slice, Matrix4fc matrix) {
		for (int i = 0; i < SLOTS; i++) {
			if (SLICES[i] == slice) {
				MATRICES[i].set(matrix);
				return;
			}
		}
		int i = next;
		next = (next + 1) % SLOTS;
		SLICES[i] = slice;
		MATRICES[i].set(matrix);
	}

	/** The matrix last written into {@code slice}, or null if it was never seen. */
	public static @Nullable Matrix4fc lookup(@Nullable Object slice) {
		if (slice == null) {
			return null;
		}
		for (int i = 0; i < SLOTS; i++) {
			if (SLICES[i] == slice) {
				return MATRICES[i];
			}
		}
		for (int i = 0; i < SLOTS; i++) {
			if (slice.equals(SLICES[i])) {
				return MATRICES[i];
			}
		}
		return null;
	}
}
