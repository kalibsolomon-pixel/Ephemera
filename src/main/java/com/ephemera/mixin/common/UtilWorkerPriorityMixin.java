package com.ephemera.mixin.common;

import com.ephemera.EphemeraCommon;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.util.Util;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Prevents background {@code Worker-Main} ForkJoin threads from oversubscribing all CPU cores
 * and preempting the Render Thread, Vulkan present lanes, GPU driver threads, or Integrated
 * Server Thread during mouse movement, chunk streaming, and frontier worldgen.
 *
 * <ul>
 *   <li>Lowers background ForkJoin worker priority to {@code NORM_PRIORITY - 1} (4) and invokes
 *       {@link EphemeraCommon#configureCurrentBackgroundWorker()} on each worker's OS thread
 *       start so Windows hybrid CPU sets steer background work off reserved foreground P-cores.</li>
 *   <li>On CPUs with &gt;= 8 hardware threads (unless {@code -Dmax.bg.threads} is explicitly set),
 *       bounds background worker parallelism to preserve cache/memory-bandwidth headroom.</li>
 * </ul>
 *
 * <p>Dedicated servers have no Render thread to protect, so both changes stand down there and
 * worldgen keeps vanilla's full worker count and priority.
 */
@Mixin(Util.class)
abstract class UtilWorkerPriorityMixin {
	@WrapOperation(
		method = "makeExecutor",
		at = @At(
			value = "NEW",
			target = "(ILjava/util/concurrent/ForkJoinPool$ForkJoinWorkerThreadFactory;Ljava/lang/Thread$UncaughtExceptionHandler;Z)Ljava/util/concurrent/ForkJoinPool;"
		)
	)
	private static ForkJoinPool ephemera$createLowerPriorityPool(
		int parallelism,
		ForkJoinPool.ForkJoinWorkerThreadFactory factory,
		Thread.UncaughtExceptionHandler handler,
		boolean asyncMode,
		Operation<ForkJoinPool> original,
		@Local(argsOnly = true) String name
	) {
		if (ephemera$isDedicatedServer()) {
			return original.call(parallelism, factory, handler, asyncMode);
		}
		AtomicInteger workerId = new AtomicInteger(1);
		ForkJoinPool.ForkJoinWorkerThreadFactory wrapped = pool -> {
			String threadName = "Worker-" + name + "-" + workerId.getAndIncrement();
			ForkJoinWorkerThread thread = new ForkJoinWorkerThread(pool) {
				@Override
				protected void onStart() {
					com.mojang.jtracy.TracyClient.setThreadName(threadName, name.hashCode());
					super.onStart();
					EphemeraCommon.configureCurrentBackgroundWorker();
				}

				@Override
				protected void onTermination(Throwable exception) {
					try {
						EphemeraCommon.unregisterCurrentBackgroundWorker();
					} finally {
						if (exception != null) {
							EphemeraCommon.LOGGER.warn("{} died", getName(), exception);
						} else {
							EphemeraCommon.LOGGER.debug("{} shutdown", getName());
						}
						super.onTermination(exception);
					}
				}
			};
			thread.setName(threadName);
			try {
				thread.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
			} catch (SecurityException ignored) {
			}
			return thread;
		};
		ForkJoinPool created = original.call(parallelism, wrapped, handler, asyncMode);
		if ("Main".equals(name)) {
			EphemeraCommon.registerBackgroundPool(created);
		}
		return created;
	}

	@Inject(method = "maxAllowedExecutorThreads", at = @At("RETURN"), cancellable = true)
	private static void ephemera$reserveForegroundCores(CallbackInfoReturnable<Integer> cir) {
		if (ephemera$isDedicatedServer()) {
			return;
		}
		if (System.getProperty("max.bg.threads") != null) {
			return;
		}
		Integer explicit = Integer.getInteger("ephemera.bgThreads");
		if (explicit != null && explicit > 0) {
			cir.setReturnValue(Math.min(cir.getReturnValueI(), explicit));
			return;
		}
		int cpus = Runtime.getRuntime().availableProcessors();
		if (cpus < 8) {
			return;
		}
		int reserve = Math.max(2, cpus / 4);
		int target = Math.max(4, cpus - reserve);
		if (cir.getReturnValueI() > target) {
			cir.setReturnValue(target);
		}
	}

	@Unique
	private static boolean ephemera$isDedicatedServer() {
		return FabricLoader.getInstance().getEnvironmentType() == EnvType.SERVER;
	}
}
