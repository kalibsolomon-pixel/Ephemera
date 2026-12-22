package com.ephemera.mixin.common;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.minecraft.server.level.ChunkTaskPriorityQueue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

@Mixin(ChunkTaskPriorityQueue.class)
interface ChunkTaskPriorityQueueAccessor {
	@Accessor("queuesPerPriority")
	List<Long2ObjectLinkedOpenHashMap<List<Runnable>>> ephemera$levels();
}
