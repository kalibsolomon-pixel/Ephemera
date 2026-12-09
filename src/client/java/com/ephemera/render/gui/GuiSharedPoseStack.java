package com.ephemera.render.gui;

import org.joml.Matrix3x2fStack;

/**
 * Render-thread-only reusable {@link Matrix3x2fStack} scoped strictly to vanilla's single outer
 * {@code Gui.extractRenderState} extraction per frame.
 *
 * <p>Any nested {@code new GuiGraphicsExtractor(...)} constructed by a mod inside a HUD/screen
 * callback sees {@code lent == true} and receives a private stack so it can never clear or alias
 * the active outer pose stack; any extractor constructed outside {@code Gui.extractRenderState}
 * sees {@code inVanillaExtract == false} and also receives a private stack.
 */
public final class GuiSharedPoseStack {
	private static Matrix3x2fStack shared;
	private static boolean inVanillaExtract;
	private static boolean lent;

	private GuiSharedPoseStack() {}

	public static void beginVanillaExtract() {
		inVanillaExtract = true;
		lent = false;
	}

	public static void endVanillaExtract() {
		inVanillaExtract = false;
		lent = false;
	}

	public static Matrix3x2fStack acquire(int stackSize, boolean allowed) {
		if (stackSize != 16 || !allowed || !inVanillaExtract || lent) {
			return new Matrix3x2fStack(stackSize);
		}
		lent = true;
		Matrix3x2fStack s = shared;
		if (s == null) {
			s = new Matrix3x2fStack(16);
			shared = s;
		}
		return s.clear();
	}
}
