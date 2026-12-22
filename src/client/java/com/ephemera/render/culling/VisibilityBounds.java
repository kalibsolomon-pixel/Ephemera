package com.ephemera.render.culling;

import net.minecraft.world.phys.AABB;

/** One dispatcher evaluation on the calling thread. Nested evaluations discard the outer hint. */
public final class VisibilityBounds {
	private static final ThreadLocal<VisibilityBounds> LOCAL = ThreadLocal.withInitial(VisibilityBounds::new);
	private Object renderer;
	private Object entity;
	private AABB bounds;

	private VisibilityBounds() {}

	public static void begin(Object renderer, Object entity) {
		VisibilityBounds entry = LOCAL.get();
		entry.renderer = renderer;
		entry.entity = entity;
		entry.bounds = null;
	}

	/** Only the uninflated, current-position renderer box is valid for occlusion. */
	public static void record(Object renderer, Object entity, AABB current) {
		VisibilityBounds entry = LOCAL.get();
		if (entry.renderer == renderer && entry.entity == entity) entry.bounds = current;
	}

	public static AABB take(Object renderer, Object entity) {
		VisibilityBounds entry = LOCAL.get();
		AABB result = entry.renderer == renderer && entry.entity == entity ? entry.bounds : null;
		entry.renderer = null;
		entry.entity = null;
		entry.bounds = null;
		return result;
	}
}
