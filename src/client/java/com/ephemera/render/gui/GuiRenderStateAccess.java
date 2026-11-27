package com.ephemera.render.gui;

import java.util.List;

/** Exposes {@code GuiRenderState} stratum list and blur split index for zero-alloc retained frame matching. */
public interface GuiRenderStateAccess {
	List<?> ephemera$strata();
	int ephemera$firstStratumAfterBlur();
}
