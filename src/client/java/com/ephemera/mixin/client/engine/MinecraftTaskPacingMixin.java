package com.ephemera.mixin.client.engine;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.pacing.FrameBudgetPacer;
import com.ephemera.core.pacing.FramePacketBudget;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.render.pacing.PacketProcessorBudgetAccess;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.GenericMessageScreen;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.ProgressScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.PacketProcessor;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Spreads bursty client chunk/light packet and task storms across adjacent render frames inside
 * {@link Minecraft#runTick(boolean)} while preserving strict FIFO packet-before-task ordering,
 * wall-clock escalation to unbounded catch-up drain, and immediate unbounded drain during loading,
 * pause, disconnect, or resource reload.
 *
 * <p>Scoped strictly to {@code Minecraft.runTick}'s {@code processQueuedPackets()} and
 * {@code runAllTasks()} call sites so {@code managedBlock}, {@code clearClientLevel},
 * {@code clearDownloadedResourcePacks}, and the integrated server thread are never affected.
 */
@Mixin(Minecraft.class)
abstract class MinecraftTaskPacingMixin {
	@Shadow public @Nullable ClientLevel level;
	@Shadow @Final public Gui gui;
	@Shadow private volatile boolean pause;
	@Shadow private @Nullable CompletableFuture<Void> pendingReload;

	@Unique private int ephemera$ticksDueThisFrame;
	@Unique private boolean ephemera$packetsDeferredThisFrame;
	@Unique private boolean ephemera$escalatedThisFrame;
	@Unique private long ephemera$taskDeadlineNs;
	@Unique private final BooleanSupplier ephemera$keepBudgeting = this::ephemera$canBudgetClientQueue;

	@ModifyExpressionValue(
		method = "runTick",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/DeltaTracker$Timer;advanceGameTime(J)I"
		)
	)
	private int ephemera$captureTicksDue(int ticks) {
		this.ephemera$ticksDueThisFrame = ticks;
		return ticks;
	}

	@Unique
	private boolean ephemera$canBudgetClientQueue() {
		if (!EphemeraCommon.config().framePacerEnabled
			|| this.level == null
			|| this.pause
			|| this.pendingReload != null
			|| this.gui == null
			|| this.gui.overlay() != null
			|| ((BlockableEventLoopInvoker) (Object) this).ephemera$shouldRunAllTasks()) {
			return false;
		}
		Screen screen = this.gui.screen();
		if (screen == null) {
			return true;
		}
		return !(screen instanceof PauseScreen
			|| screen instanceof LevelLoadingScreen
			|| screen instanceof ProgressScreen
			|| screen instanceof GenericMessageScreen
			|| screen instanceof DisconnectedScreen
			|| screen instanceof ConnectScreen);
	}

	@WrapOperation(
		method = "runTick",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/network/PacketProcessor;processQueuedPackets()V"
		)
	)
	private void ephemera$paceQueuedPackets(PacketProcessor processor, Operation<Void> original) {
		this.ephemera$packetsDeferredThisFrame = false;
		this.ephemera$escalatedThisFrame = false;
		this.ephemera$taskDeadlineNs = Long.MAX_VALUE;
		FrameBudgetPacer frameBudget = EphemeraPacerRuntime.budget();
		int cappedFps = frameBudget.effectiveTargetFps();
		FramePacketBudget packetBudget = EphemeraPacerRuntime.packetBudget();
		if (this.ephemera$ticksDueThisFrame > 0) {
			// Frames about to run a 20 Hz simulation tick always drain all queued packets before
			// tick() so combat/knockback/move packets are never split across ticks.
			packetBudget.clearBacklog();
			original.call(processor);
			return;
		}
		if (!(processor instanceof PacketProcessorBudgetAccess budgeted) || !ephemera$canBudgetClientQueue()) {
			packetBudget.clearBacklog();
			original.call(processor);
			return;
		}
		if (!budgeted.ephemera$hasQueuedPackets()) {
			// Leave backlog state for ephemera$paceRunAllTasks so standalone task bursts can escalate.
			return;
		}
		long nowNs = System.nanoTime();
		long headroomNs = cappedFps > 0 ? frameBudget.remainingCappedPeriodHeadroomNs(nowNs) : Long.MAX_VALUE;
		long budgetNs = packetBudget.computeBudgetNs(cappedFps, headroomNs, nowNs);
		if (budgetNs == Long.MAX_VALUE) {
			this.ephemera$escalatedThisFrame = true;
			packetBudget.recordEscalationDrain();
			original.call(processor);
			return;
		}
		long deadlineNs = nowNs + budgetNs;
		this.ephemera$taskDeadlineNs = deadlineNs;
		boolean hasRemaining = budgeted.ephemera$processQueuedPacketsBudgeted(deadlineNs, this.ephemera$keepBudgeting);
		this.ephemera$packetsDeferredThisFrame = hasRemaining;
		if (hasRemaining) {
			packetBudget.observeDrainResult(true, System.nanoTime());
		}
	}

	@WrapOperation(
		method = "runTick",
		at = @At(
			value = "INVOKE",
			target = "Lnet/minecraft/client/Minecraft;runAllTasks()V"
		)
	)
	private void ephemera$paceRunAllTasks(Minecraft instance, Operation<Void> original) {
		FrameBudgetPacer frameBudget = EphemeraPacerRuntime.budget();
		int cappedFps = frameBudget.effectiveTargetFps();
		FramePacketBudget packetBudget = EphemeraPacerRuntime.packetBudget();
		int ticksDue = this.ephemera$ticksDueThisFrame;
		this.ephemera$ticksDueThisFrame = 0;
		if (ticksDue > 0) {
			packetBudget.clearBacklog();
			original.call(instance);
			return;
		}
		if (!ephemera$canBudgetClientQueue() || this.ephemera$escalatedThisFrame) {
			packetBudget.clearBacklog();
			original.call(instance);
			return;
		}
		// Never allow queued client tasks to overtake deferred packets on the same frame:
		// packets drain to completion first (within the wall-clock catch-up bound), then tasks run.
		if (this.ephemera$packetsDeferredThisFrame) {
			return;
		}
		BlockableEventLoopInvoker loop = (BlockableEventLoopInvoker) (Object) instance;
		long deadlineNs = this.ephemera$taskDeadlineNs;
		if (deadlineNs == Long.MAX_VALUE) {
			// Quiet packet queue: always invoke pollTask() first so vanilla's delayed-crash check
			// runs every frame and empty queues return in O(1) without reading System.nanoTime().
			if (!loop.ephemera$pollTask()) {
				packetBudget.clearBacklog();
				return;
			}
			if (!ephemera$canBudgetClientQueue()) {
				packetBudget.clearBacklog();
				original.call(instance);
				return;
			}
			long nowNs = System.nanoTime();
			long headroomNs = cappedFps > 0 ? frameBudget.remainingCappedPeriodHeadroomNs(nowNs) : Long.MAX_VALUE;
			long budgetNs = packetBudget.computeBudgetNs(cappedFps, headroomNs, nowNs);
			if (budgetNs == Long.MAX_VALUE) {
				packetBudget.recordEscalationDrain();
				original.call(instance);
				return;
			}
			deadlineNs = nowNs + budgetNs;
		} else {
			// Packets drained completely on this frame (!packetsDeferredThisFrame), so guarantee
			// at least one pollTask() for forward progress and vanilla's delayed-crash check
			// before enforcing the shared packet+task deadline.
			if (!loop.ephemera$pollTask()) {
				packetBudget.observeDrainResult(false, 0L);
				return;
			}
			if (!ephemera$canBudgetClientQueue()) {
				packetBudget.clearBacklog();
				original.call(instance);
				return;
			}
			long nowNs = System.nanoTime();
			if (nowNs >= deadlineNs) {
				if (!loop.ephemera$pendingRunnables().isEmpty()) {
					packetBudget.observeDrainResult(true, nowNs);
				} else {
					packetBudget.observeDrainResult(false, 0L);
				}
				return;
			}
		}

		int polled = 0;
		while (loop.ephemera$pollTask()) {
			if (!ephemera$canBudgetClientQueue()) {
				packetBudget.clearBacklog();
				original.call(instance);
				return;
			}
			if ((++polled & 3) == 0) {
				long nowNs = System.nanoTime();
				if (nowNs >= deadlineNs) {
					if (!loop.ephemera$pendingRunnables().isEmpty()) {
						packetBudget.observeDrainResult(true, nowNs);
					} else {
						packetBudget.observeDrainResult(false, 0L);
					}
					return;
				}
			}
		}
		packetBudget.observeDrainResult(false, 0L);
	}
}
