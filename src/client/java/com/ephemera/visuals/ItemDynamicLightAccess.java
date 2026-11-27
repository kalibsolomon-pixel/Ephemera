package com.ephemera.visuals;

/** Direct primitive cache field on {@code Item} for zero-lookup dynamic light emission queries. */
public interface ItemDynamicLightAccess {
	int ephemera$getDynamicLight();
	void ephemera$setDynamicLight(int level);
}
