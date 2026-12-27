package com.ephemera.mixin.common;

import com.ephemera.engine.chunk.ChunkLoadParallelism;
import net.minecraft.server.level.ChunkTaskDispatcher;
import net.minecraft.server.level.ChunkTaskPriorityQueue;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Map;

/** Only read on the dispatcher's own thread, like the queue itself. */
@Mixin(ChunkTaskDispatcher.class)
abstract class ChunkTicketBacklogMixin implements ChunkLoadParallelism.Backlog {
	@Shadow @Final private ChunkTaskPriorityQueue queue;

	@Override
	public int ephemera$backlog() {
		if (!(queue instanceof ChunkTaskPriorityQueueAccessor acc)) {
			return 0;
		}
		int waiting = 0;
		for (Map<?, ?> level : acc.ephemera$levels()) waiting += level.size();
		return waiting;
	}
}
