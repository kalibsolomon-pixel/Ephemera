package com.ephemera.mixin.client.engine;

import com.ephemera.EphemeraCommon;
import com.ephemera.visuals.VisualsDiagnostics;
import com.ephemera.core.pacing.FrameBudgetPacer;
import com.ephemera.core.pacing.FramePacketBudget;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.ephemera.render.pacing.PacketProcessorBudgetAccess;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import net.minecraft.client.Minecraft;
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
	@Shadow private volatile boolean pause;
	@Shadow private @Nullable CompletableFuture<Void> pendingReload;

	@Unique private int ephemera$ticksDueThisFrame;
	@Unique private boolean ephemera$packetsDeferredThisFrame;
	@Unique private boolean ephemera$escalatedThisFrame;
	@Unique private long ephemera$taskDeadlineNs;
	@Unique private final BooleanSupplier ephemera$keepBudgeting = this::ephemera$canBudgetClientQueue;
	@Unique private final BooleanSupplier ephemera$pollNextTask = this::ephemera$pollOneTask;

	@Unique
	private boolean ephemera$pollOneTask() {
		return (Object) this instanceof BlockableEventLoopInvoker loop && loop.ephemera$pollTask();
	}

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
		Minecraft mc = (Minecraft) (Object) this;
		if (!EphemeraCommon.config().framePacerEnabled
			|| this.level == null
			|| this.pause
			|| this.pendingReload != null
			|| mc.gui == null
			|| mc.gui.overlay() != null
			|| !((Object) this instanceof BlockableEventLoopInvoker loop)
			|| loop.ephemera$shouldRunAllTasks()) {
			return false;
		}
		Screen screen = mc.gui.screen();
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
		FrameBudgetPacer budget = EphemeraPacerRuntime.budget();
		budget.beginOptionalWork(ephemera$ticksDueThisFrame, EphemeraCommon.config().framePacerAdaptiveUploadBudget
			&& ephemera$canBudgetClientQueue());
		boolean record = VisualsDiagnostics.recording();
		boolean stallTrack = FrameStallDiagnostics.isEnabled();
		boolean measure = record || stallTrack || (budget.sharingOptionalWork() && processor instanceof PacketProcessorBudgetAccess a
			&& a.ephemera$hasQueuedPackets());
		long start = measure ? System.nanoTime() : 0L;
		try {
			ephemera$drainPackets(processor, original);
		} finally {
			if (measure) {
				long elapsed = System.nanoTime() - start;
				budget.chargeOptional(elapsed);
				if (record) VisualsDiagnostics.packetsProcessed(elapsed);
				if (stallTrack) FrameStallDiagnostics.addPacketNs(elapsed);
			}
		}
	}

	@Unique
	private void ephemera$drainPackets(PacketProcessor processor, Operation<Void> original) {
		this.ephemera$packetsDeferredThisFrame = false;
		this.ephemera$escalatedThisFrame = false;
		this.ephemera$taskDeadlineNs = Long.MAX_VALUE;
		FrameBudgetPacer frameBudget = EphemeraPacerRuntime.budget();
		FramePacketBudget packetBudget = EphemeraPacerRuntime.packetBudget();
		boolean tick = this.ephemera$ticksDueThisFrame > 0;
		if (!(processor instanceof PacketProcessorBudgetAccess budgeted) || !ephemera$canBudgetClientQueue()) {
			packetBudget.clearBacklog();
			original.call(processor);
			return;
		}
		if (tick && !FramePacketBudget.sliceTickBurst(frameBudget, this.ephemera$ticksDueThisFrame, packetBudget.hasBacklog())) {
			packetBudget.clearBacklog();
			if (FrameStallDiagnostics.isEnabled()) {
				budgeted.ephemera$processQueuedPacketsBudgeted(Long.MAX_VALUE, Long.MAX_VALUE, this.ephemera$keepBudgeting, true);
			} else {
				original.call(processor);
			}
			return;
		}
		if (!budgeted.ephemera$hasQueuedPackets()) {
			// Leave backlog state for ephemera$paceRunAllTasks so standalone task bursts can escalate.
			return;
		}
		long nowNs = System.nanoTime();
		long budgetNs = tick
			? packetBudget.computeTickBudgetNs(frameBudget, nowNs)
			: packetBudget.computeBudgetNs(frameBudget, nowNs);
		if (budgetNs == Long.MAX_VALUE) {
			this.ephemera$escalatedThisFrame = true;
			packetBudget.recordEscalationDrain();
			if (FrameStallDiagnostics.isEnabled()) {
				budgeted.ephemera$processQueuedPacketsBudgeted(Long.MAX_VALUE, Long.MAX_VALUE, this.ephemera$keepBudgeting, tick);
			} else {
				original.call(processor);
			}
			packetBudget.observeDrainDuration(System.nanoTime() - nowNs);
			return;
		}
		long deadlineNs = nowNs + budgetNs;
		long hardDeadlineNs = Math.max(deadlineNs, nowNs + FramePacketBudget.MAX_BUDGETED_SLICE_NS);
		this.ephemera$taskDeadlineNs = deadlineNs;
		boolean hasRemaining = budgeted.ephemera$processQueuedPacketsBudgeted(deadlineNs, hardDeadlineNs, this.ephemera$keepBudgeting, tick);
		long endNs = System.nanoTime();
		packetBudget.observeDrainDuration(endNs - nowNs);
		this.ephemera$packetsDeferredThisFrame = hasRemaining;
		if (hasRemaining) {
			packetBudget.observeDrainResult(true, endNs);
			if (tick) {
				packetBudget.observeTickDeferred();
			}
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
		FramePacketBudget packetBudget = EphemeraPacerRuntime.packetBudget();
		int ticksDue = this.ephemera$ticksDueThisFrame;
		this.ephemera$ticksDueThisFrame = 0;
		// Queued tasks must never overtake a deferred chunk, including on tick frames.
		if (this.ephemera$packetsDeferredThisFrame) {
			return;
		}
		boolean stallDiag = FrameStallDiagnostics.isEnabled();
		if (ticksDue > 1 || (ticksDue == 1 && !frameBudget.sharingOptionalWork()) || !ephemera$canBudgetClientQueue() || this.ephemera$escalatedThisFrame) {
			packetBudget.clearBacklog();
			long diagStart = stallDiag ? System.nanoTime() : 0L;
			original.call(instance);
			if (diagStart != 0L) FrameStallDiagnostics.addTaskNs(System.nanoTime() - diagStart);
			return;
		}
		if (!((Object) instance instanceof BlockableEventLoopInvoker loop)) {
			packetBudget.clearBacklog();
			long diagStart = stallDiag ? System.nanoTime() : 0L;
			original.call(instance);
			if (diagStart != 0L) FrameStallDiagnostics.addTaskNs(System.nanoTime() - diagStart);
			return;
		}
		boolean measure = frameBudget.sharingOptionalWork() && !loop.ephemera$pendingRunnables().isEmpty();
		long start = (measure || stallDiag) ? System.nanoTime() : 0L;
		try {
			if (packetBudget.drainTasks(frameBudget, this.ephemera$taskDeadlineNs,
					loop.ephemera$pendingRunnables(), this.ephemera$pollNextTask, this.ephemera$keepBudgeting)) {
				original.call(instance);
			}
		} finally {
			if (start != 0L) {
				long elapsed = System.nanoTime() - start;
				if (measure) frameBudget.chargeOptional(elapsed);
				if (stallDiag) FrameStallDiagnostics.addTaskNs(elapsed);
			}
		}
	}
}
