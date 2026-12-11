package com.ephemera.mixin.common;

import com.ephemera.engine.common.FastEntitySectionQuery;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces the allocating {@code LongAVLTreeSet.subSet} + full-X-slice tree traversal in
 * {@link EntitySectionStorage#forEachAccessibleNonEmptySection} with a 2-line static trampoline
 * into {@link FastEntitySectionQuery#tryForEach} (eliminating the per-query {@code @WrapMethod}
 * {@code Operation} allocation as well).
 */
@Mixin(EntitySectionStorage.class)
abstract class EntitySectionStorageFastMixin<T extends EntityAccess> {
	@Shadow @Final private Long2ObjectMap<EntitySection<T>> sections;

	@Inject(method = "forEachAccessibleNonEmptySection", at = @At("HEAD"), cancellable = true)
	private void ephemera$fastSectionQuery(
			AABB box,
			AbortableIterationConsumer<EntitySection<T>> consumer,
			CallbackInfo ci) {
		if (FastEntitySectionQuery.tryForEach(this.sections, box, consumer)) {
			ci.cancel();
		}
	}
}
