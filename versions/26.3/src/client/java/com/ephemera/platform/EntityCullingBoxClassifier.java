package com.ephemera.platform;

import java.lang.reflect.Method;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;

/**
 * Classifies {@link EntityRenderer#getBoundingBoxForCulling(net.minecraft.world.entity.Entity, float)}
 * overrides once per renderer class so both frustum culling and occlusion culling can read
 * {@code entity.getBoundingBox()} directly without allocating an interpolated {@code AABB}.
 */
public final class EntityCullingBoxClassifier {
	public static final byte BOX_STANDARD = 0;
	public static final byte BOX_LIVING = 1;
	public static final byte BOX_CUSTOM = 2;

	private static final ClassValue<Byte> CULL_BOX_KIND = new ClassValue<>() {
		@Override
		protected Byte computeValue(Class<?> type) {
			boolean sawLiving = false;
			for (Class<?> c = type; c != null && c != EntityRenderer.class; c = c.getSuperclass()) {
				for (Method m : c.getDeclaredMethods()) {
					if (m.isSynthetic() || m.isBridge()) {
						continue;
					}
					if ("getBoundingBoxForCulling".equals(m.getName()) && m.getParameterCount() == 2) {
						Class<?>[] params = m.getParameterTypes();
						if (params[1] == float.class) {
							if (c == LivingEntityRenderer.class) {
								sawLiving = true;
							} else {
								return BOX_CUSTOM;
							}
						}
					}
				}
			}
			return sawLiving ? BOX_LIVING : BOX_STANDARD;
		}
	};

	private EntityCullingBoxClassifier() {}

	public static byte kindOf(Class<?> rendererClass) {
		return CULL_BOX_KIND.get(rendererClass);
	}
}
