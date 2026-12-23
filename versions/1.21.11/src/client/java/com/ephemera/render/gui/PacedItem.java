package com.ephemera.render.gui;

/** The picture of a moving item icon. */
public interface PacedItem {
	/** When it was last drawn, in nanoseconds. */
	long ephemera$drawn();

	void ephemera$drawn(long time);
}
