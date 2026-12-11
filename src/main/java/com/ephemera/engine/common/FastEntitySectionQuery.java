package com.ephemera.engine.common;

import com.ephemera.EphemeraCommon;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.core.SectionPos;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.phys.AABB;

/**
 * Direct zero-allocation section-map probe for compact {@code EntitySectionStorage} bounding-box
 * queries (&le; 64 sections), preserving vanilla's exact {@code x -> z -> y} probe order while
 * letting {@code EntitySectionStorageFastMixin} use a 2-line inlineable HEAD trampoline instead
 * of an allocating {@code @WrapMethod}.
 */
public final class FastEntitySectionQuery {
	private static final long DIRECT_PROBE_LIMIT = 64L;

	private FastEntitySectionQuery() {}

	public static <T extends EntityAccess> boolean tryForEach(
			Long2ObjectMap<EntitySection<T>> map,
			AABB box,
			AbortableIterationConsumer<EntitySection<T>> consumer) {
		if (!EphemeraCommon.config().engineFastEntityLookup) {
			return false;
		}
		if (map.isEmpty()) {
			return true;
		}
		int minX = SectionPos.posToSectionCoord(box.minX - 2.0);
		int minY = SectionPos.posToSectionCoord(box.minY - 4.0);
		int minZ = SectionPos.posToSectionCoord(box.minZ - 2.0);
		int maxX = SectionPos.posToSectionCoord(box.maxX + 2.0);
		int maxY = SectionPos.posToSectionCoord(box.maxY + 0.0);
		int maxZ = SectionPos.posToSectionCoord(box.maxZ + 2.0);

		long dx = (long) maxX - minX + 1L;
		long dy = (long) maxY - minY + 1L;
		long dz = (long) maxZ - minZ + 1L;
		if (dx <= 0L || dy <= 0L || dz <= 0L || dx > DIRECT_PROBE_LIMIT
				|| dy > DIRECT_PROBE_LIMIT || dz > DIRECT_PROBE_LIMIT
				|| dx * dy * dz > DIRECT_PROBE_LIMIT) {
			return false;
		}

		for (int x = minX; x <= maxX; x++) {
			for (int z = minZ; z <= maxZ; z++) {
				for (int y = minY; y <= maxY; y++) {
					EntitySection<T> section = map.get(SectionPos.asLong(x, y, z));
					if (section != null && !section.isEmpty() && section.getStatus().isAccessible()) {
						if (consumer.accept(section).shouldAbort()) {
							return true;
						}
					}
				}
			}
		}
		return true;
	}
}
