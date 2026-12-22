package com.ephemera.render.backend;

import com.ephemera.core.render.SubmitDepth;

/**
 * Submit ring size shared by the OpenGL command encoder's fences and its persistent mapping's
 * rotations. Both index by {@code currentSubmitSlot()}, so they grow to {@link SubmitDepth#MAX}
 * together or not at all: the encoder only expands once the rotation mixin has marked itself
 * applied, which happens when the persistent mapping class initializes.
 */
public final class GlRingDepth {
	// Split so the version rename of the outer class also reaches this nested class name.
	private static final String PERSISTENT_MAPPING = "com.mojang.blaze3d.opengl.GlTransientMemory" + "$PersistentMapping";
	private static volatile boolean rotationsExpanded;
	private static int slots;

	private GlRingDepth() {}

	/** Called by the rotation mixin from the persistent mapping's static initializer. */
	public static void markRotationsExpanded() {
		rotationsExpanded = true;
	}

	/** Fence and rotation slots for new encoders. Render thread. */
	public static int slots() {
		int s = slots;
		if (s == 0) {
			try {
				Class.forName(PERSISTENT_MAPPING, true, GlRingDepth.class.getClassLoader());
			} catch (Throwable ignored) {
				// Missing class or failed init: stay at vanilla depth.
			}
			s = rotationsExpanded ? SubmitDepth.MAX : SubmitDepth.VANILLA;
			slots = s;
		}
		return s;
	}
}
