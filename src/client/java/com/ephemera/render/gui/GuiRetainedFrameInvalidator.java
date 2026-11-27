package com.ephemera.render.gui;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Atomic monotonic invalidation counter for {@code GuiRetainedFrameCache}, bumped whenever font
 * glyph pages, textures, item-atlas allocations, or GUI feature settings change.
 */
public final class GuiRetainedFrameInvalidator {
	private static final AtomicLong EPOCH = new AtomicLong(1L);

	private GuiRetainedFrameInvalidator() {}

	public static long epoch() {
		return EPOCH.get();
	}

	public static void bump() {
		EPOCH.incrementAndGet();
	}
}
