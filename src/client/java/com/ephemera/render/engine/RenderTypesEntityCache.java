package com.ephemera.render.engine;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.resources.Identifier;

/**
 * Bounded, rotating lookup cache for {@code RenderTypes.entityCutout}, {@code entityTranslucent},
 * and {@code entityCutoutZOffset} that avoids per-call {@code Pair<Identifier, Boolean>}
 * allocations in vanilla's {@code Util.memoize}.
 *
 * <p>Cleared on world unload and resource reload via {@code MemoryLeakGuard}, and rotated cleanly
 * when {@link #MAX_ENTRIES} is reached (e.g. after hours of unique multiplayer player skins) so
 * the hot working set stays cached instead of freezing at a 0% hit rate.
 */
public final class RenderTypesEntityCache {
	public static final int MAX_ENTRIES = 2048;

	private static final ConcurrentHashMap<Identifier, RenderType> CUTOUT_T = new ConcurrentHashMap<>(64);
	private static final ConcurrentHashMap<Identifier, RenderType> CUTOUT_F = new ConcurrentHashMap<>(64);
	private static final ConcurrentHashMap<Identifier, RenderType> TRANS_T = new ConcurrentHashMap<>(64);
	private static final ConcurrentHashMap<Identifier, RenderType> TRANS_F = new ConcurrentHashMap<>(64);
	private static final ConcurrentHashMap<Identifier, RenderType> CUTOUT_Z_T = new ConcurrentHashMap<>(32);
	private static final ConcurrentHashMap<Identifier, RenderType> CUTOUT_Z_F = new ConcurrentHashMap<>(32);

	private RenderTypesEntityCache() {}

	public static RenderType entityCutout(BiFunction<Identifier, Boolean, RenderType> fallback, Identifier texture, boolean outline) {
		return lookup(outline ? CUTOUT_T : CUTOUT_F, fallback, texture, outline);
	}

	public static RenderType entityTranslucent(BiFunction<Identifier, Boolean, RenderType> fallback, Identifier texture, boolean outline) {
		return lookup(outline ? TRANS_T : TRANS_F, fallback, texture, outline);
	}

	public static RenderType entityCutoutZOffset(BiFunction<Identifier, Boolean, RenderType> fallback, Identifier texture, boolean outline) {
		return lookup(outline ? CUTOUT_Z_T : CUTOUT_Z_F, fallback, texture, outline);
	}

	public static void clear() {
		CUTOUT_T.clear();
		CUTOUT_F.clear();
		TRANS_T.clear();
		TRANS_F.clear();
		CUTOUT_Z_T.clear();
		CUTOUT_Z_F.clear();
	}

	private static RenderType lookup(
		ConcurrentHashMap<Identifier, RenderType> cache,
		BiFunction<Identifier, Boolean, RenderType> fallback,
		Identifier texture,
		boolean outline
	) {
		RenderType rt = cache.get(texture);
		if (rt != null) {
			return rt;
		}
		rt = fallback.apply(texture, outline);
		if (rt != null) {
			if (cache.size() >= MAX_ENTRIES) {
				cache.clear();
			}
			cache.put(texture, rt);
		}
		return rt;
	}
}
