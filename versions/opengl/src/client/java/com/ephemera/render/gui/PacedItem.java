package com.ephemera.render.gui;

/** The picture of a moving item icon. */
public interface PacedItem {
	/** When it was last drawn, in nanoseconds. */
	long ephemera$drawn();

	void ephemera$drawn(long time);

	/** Has it drawn again. 1.21.11 decides that by itself. */
	default void ephemera$redraw() {}
}
