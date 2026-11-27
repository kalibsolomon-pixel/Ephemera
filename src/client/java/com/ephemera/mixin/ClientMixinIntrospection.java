package com.ephemera.mixin;

import java.lang.reflect.Method;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;

/**
 * Runtime introspection helper for detecting foreign (non-Ephemera) mixins merged onto a target
 * class before enabling bypass fast paths (e.g. direct particle emission or direct ModelPart
 * Euler rotation). Fails closed if inspection throws.
 */
public final class ClientMixinIntrospection {
	private ClientMixinIntrospection() {}

	public static boolean hasForeignMixins(Class<?> target) {
		if (target == null) {
			return true;
		}
		try {
			for (Method m : target.getDeclaredMethods()) {
				MixinMerged merged = m.getAnnotation(MixinMerged.class);
				if (merged != null) {
					String name = merged.mixin();
					if (name == null || !name.startsWith("com.ephemera.")) {
						return true;
					}
				}
			}
			return false;
		} catch (Throwable t) {
			return true;
		}
	}
}
