package com.ephemera.mixin.client.engine;

import net.minecraft.util.thread.BlockableEventLoop;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Invoker for {@link BlockableEventLoop}'s protected task-queue helpers, avoiding invalid
 * superclass {@code @Shadow} declarations on {@code @Mixin(Minecraft.class)}.
 */
@Mixin(BlockableEventLoop.class)
public interface BlockableEventLoopInvoker {
	@Invoker("pollTask")
	boolean ephemera$pollTask();

	@Invoker("shouldRunAllTasks")
	boolean ephemera$shouldRunAllTasks();
}
