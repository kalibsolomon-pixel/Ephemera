package com.ephemera.core.gui;

/**
 * Spreads the redraws of moving item icons over the frames, so each one is redrawn a set number of times a
 * second and no frame has to redraw them all. Render thread only.
 */
public final class RedrawPacer {
	private long now, frameNs;
	private int asked, askedBefore, left;
	private long period;

	/** Before the icons of a frame. */
	public void frame(long time, long periodNs) {
		frameNs = now == 0L ? periodNs : Math.max(0L, time - now);
		now = time;
		period = periodNs;
		askedBefore = asked;
		asked = 0;
		// As many as have to be done in this frame for all of them to get their turn in time.
		left = frameNs >= periodNs ? Integer.MAX_VALUE : (int) ((askedBefore * frameNs + periodNs - 1) / periodNs);
	}

	/** Whether an icon drawn at {@code drawn} is redrawn in this frame. */
	public boolean due(long drawn) {
		asked++;
		// Nearest frame, so the rate is right on average.
		if (left <= 0 || now - drawn + frameNs / 2 < period) return false;
		left--;
		return true;
	}

	/** The time to remember for an icon that is redrawn in this frame. */
	public long time() {
		return now;
	}
}
