package com.ephemera.mixin.common;

import com.mojang.jtracy.TracyClient;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Eliminates cross-thread {@code ACTIVE_COUNT} atomic cache-line bouncing, per-call
 * {@code ThreadLocal.get()} lookups, and cancellable {@code CallbackInfoReturnable} allocations in
 * {@link Profiler#use} when vanilla wraps frames/ticks in {@link InactiveProfiler} while neither
 * F3 profiling nor Tracy is active (~1.05 MB/6 s saved).
 */
@Mixin(Profiler.class)
abstract class ProfilerFastMixin {
	@Shadow @Final private static AtomicInteger ACTIVE_COUNT;
	@Shadow private static void startUsing(ProfilerFiller filler) { throw new AssertionError(); }
	@Shadow private static void stopUsing() { throw new AssertionError(); }

	@Unique private static final Profiler.Scope EPHEMERA$NOOP_SCOPE = () -> {};

	/**
	 * @author Ephemera
	 * @reason Avoids {@code CallbackInfoReturnable} and {@code ACTIVE_COUNT} atomic bounce on inactive profiling scopes.
	 */
	@Overwrite
	public static Profiler.Scope use(ProfilerFiller filler) {
		if (filler instanceof InactiveProfiler && ACTIVE_COUNT.get() == 0 && !TracyClient.isAvailable()) {
			return EPHEMERA$NOOP_SCOPE;
		}
		startUsing(filler);
		return ProfilerFastMixin::stopUsing;
	}
}
