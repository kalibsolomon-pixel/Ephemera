package com.ephemera.render.culling;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.world.phys.AABB;

/** One dispatcher evaluation on the calling thread. Nested evaluations discard the outer hint. */
public final class VisibilityBounds {
	private static final VisibilityBounds RENDER = new VisibilityBounds();
	private static final ThreadLocal<VisibilityBounds> LOCAL = ThreadLocal.withInitial(VisibilityBounds::new);
	private static volatile Thread renderThread;
	private Object renderer;
	private Object entity;
	private AABB bounds;

	private VisibilityBounds() {}

	private static VisibilityBounds current() {
		Thread cur = Thread.currentThread();
		if (cur == renderThread) {
			return RENDER;
		}
		if (renderThread == null && RenderSystem.isOnRenderThread()) {
			renderThread = cur;
			return RENDER;
		}
		return LOCAL.get();
	}

	public static void begin(Object renderer, Object entity) {
		VisibilityBounds entry = current();
		entry.renderer = renderer;
		entry.entity = entity;
		entry.bounds = null;
	}

	/** Only the uninflated, current-position renderer box is valid for occlusion. */
	public static void record(Object renderer, Object entity, AABB current) {
		VisibilityBounds entry = current();
		if (entry.renderer == renderer && entry.entity == entity) entry.bounds = current;
	}

	public static AABB take(Object renderer, Object entity) {
		VisibilityBounds entry = current();
		AABB result = entry.renderer == renderer && entry.entity == entity ? entry.bounds : null;
		entry.renderer = null;
		entry.entity = null;
		entry.bounds = null;
		return result;
	}
}
