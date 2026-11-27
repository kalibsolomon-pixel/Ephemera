package com.ephemera.mixin.client.engine;

import java.util.Queue;
import net.minecraft.util.thread.BlockableEventLoop;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Invoker/accessor for {@link BlockableEventLoop}'s protected task-queue helpers, avoiding invalid
 * superclass {@code @Shadow} declarations on {@code @Mixin(Minecraft.class)} and O(N)
 * {@code ConcurrentLinkedQueue.size()} scans.
 */
@Mixin(BlockableEventLoop.class)
public interface BlockableEventLoopInvoker {
	@Accessor("pendingRunnables")
	Queue<?> ephemera$pendingRunnables();

	@Invoker("pollTask")
	boolean ephemera$pollTask();

	@Invoker("shouldRunAllTasks")
	boolean ephemera$shouldRunAllTasks();
}
