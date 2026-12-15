package com.ephemera.mixin.common;

import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Avoids allocating {@code Int2ObjectOpenHashMap$ValueIterator} on every
 * {@link Level#getEntities(net.minecraft.world.entity.Entity, net.minecraft.world.phys.AABB, java.util.function.Predicate)}
 * call when the level has no active {@link EnderDragonPart}s (the entire Overworld, Nether, and
 * post-dragon End — ~4.9 MB/6 s on the server thread in crowded worlds).
 */
@Mixin(Level.class)
abstract class LevelDragonPartsFastMixin {
	@Redirect(
		method = "getEntities(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/phys/AABB;Ljava/util/function/Predicate;)Ljava/util/List;",
		at = @At(value = "INVOKE", target = "Ljava/util/Collection;iterator()Ljava/util/Iterator;")
	)
	private Iterator<EnderDragonPart> ephemera$skipEmptyDragonPartsIterator(Collection<EnderDragonPart> parts) {
		return parts.isEmpty() ? Collections.emptyIterator() : parts.iterator();
	}
}
