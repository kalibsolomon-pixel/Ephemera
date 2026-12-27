package com.ephemera.mixin.client.backend;

import com.ephemera.EphemeraCommon;
import com.ephemera.core.render.SubmitDepth;
import com.ephemera.render.backend.GlDxgiAsyncPresenter;
import com.ephemera.render.backend.GlEncoderBridge;
import com.ephemera.render.backend.GlRingDepth;
import com.ephemera.render.pacing.EphemeraPacerRuntime;
import org.lwjgl.opengl.GL33C;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Lets uncapped OpenGL frames keep three submits in flight. The fence ring and the persistent
 * mapping's rotations grow together ({@link GlRingDepth}); each submit then waits for
 * {@code next - depth} instead of {@code next - 2}. {@code GlCommandEncoderMixin.awaitSubmit}
 * indexes and retires fences by {@code fences.length}, so it needs no change.
 */
@Mixin(targets = "com.mojang.blaze3d.opengl.GlCommandEncoder")
abstract class GlSubmitDepthMixin {
	@Shadow @Final private long[] fences;
	@Shadow private long currentSubmitIndex;

	@Unique private static final boolean EPHEMERA$BENCH = System.getProperty("ephemera.bench.runId") != null;
	@Unique private boolean ephemera$reportedScreenDepth;
	@Unique private int ephemera$waitDepth = SubmitDepth.VANILLA;

	@ModifyConstant(method = "<init>", constant = @Constant(intValue = 2, ordinal = 0))
	private int ephemera$fenceSlots(int vanillaSlots) {
		return this instanceof GlEncoderBridge ? GlRingDepth.slots() : vanillaSlots;
	}

	@ModifyConstant(method = "currentSubmitSlot", constant = @Constant(longValue = 2L, ordinal = 0))
	private long ephemera$slotModulus(long vanillaSlots) {
		return fences.length;
	}

	/**
	 * After a deep submit the next shallower one skips a wait, so the fence of
	 * {@code currentSubmitIndex - slots} can still occupy the slot vanilla is about to fill. Every
	 * depth waits for at least {@code next - slots}, and fences signal in order, so it has
	 * completed: delete it instead of leaking the sync object.
	 */
	// At the fence creation site the device has made its GL context current (26.4+).
	@Inject(method = "submit", at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/GL33C;glFenceSync(II)J"))
	private void ephemera$chooseDepth(CallbackInfo ci) {
		long[] ring = fences;
		int slot = (int) (currentSubmitIndex % ring.length);
		long stale = ring[slot];
		if (stale != 0L) {
			GL33C.glDeleteSync(stale);
			ring[slot] = 0L;
		}
		int desired = this instanceof GlEncoderBridge
			? SubmitDepth.select(EphemeraCommon.config().backendGlThroughputQueue,
				EphemeraPacerRuntime.allowGlDeepQueue(), false, GlDxgiAsyncPresenter.ownsCurrentFrame())
			: SubmitDepth.VANILLA;
		int ramped = SubmitDepth.ramp(ephemera$waitDepth, desired);
		ephemera$waitDepth = Math.min(ramped, ring.length);
		if (EPHEMERA$BENCH && !ephemera$reportedScreenDepth && EphemeraPacerRuntime.allowGlDeepQueue()) {
			var screen = net.minecraft.client.Minecraft.getInstance().gui.screen();
			if (screen != null) {
				ephemera$reportedScreenDepth = true;
				org.slf4j.LoggerFactory.getLogger("Ephemera/OpenGL").info("OpenGL screen={}, submitDepth={}, frameProbe={}",
					screen.getClass().getSimpleName(), ephemera$waitDepth, EphemeraPacerRuntime.allowGlFrameProbe());
			}
		}
	}

	@ModifyConstant(method = "submit", constant = @Constant(longValue = 2L, ordinal = 0))
	private long ephemera$waitDepth(long vanillaDepth) {
		return ephemera$waitDepth;
	}
}
