package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.SectionDirtyBitSink;
import com.ephemera.render.terrain.SectionDirtyStateBinding;
import com.ephemera.render.terrain.TerrainTopology;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Bumps {@link TerrainTopology#dirtySections()} and keeps {@code SectionUpdateTracker}'s
 * L1-resident dirty bitset synchronized whenever any {@code SectionDirtyState} changes state.
 */
@Mixin(targets = "net.minecraft.client.SectionUpdateTracker$SectionDirtyState")
abstract class SectionDirtyStateEpochMixin implements SectionDirtyStateBinding {
	@Shadow private boolean isDirty;

	@Unique private SectionDirtyBitSink ephemera$dirtySink;
	@Unique private int ephemera$dirtySlot = -1;

	@Override
	public void ephemera$bindDirtySink(SectionDirtyBitSink sink, int slot) {
		this.ephemera$dirtySink = sink;
		this.ephemera$dirtySlot = slot;
	}

	@Inject(method = "<init>", at = @At("RETURN"))
	private void ephemera$onCreateDirty(CallbackInfo ci) {
		if (this.isDirty) {
			TerrainTopology.bumpDirtySections();
		}
	}

	@Inject(method = "setDirty(Z)V", at = @At("TAIL"))
	private void ephemera$onSetDirty(boolean fromPlayer, CallbackInfo ci) {
		TerrainTopology.bumpDirtySections();
		SectionDirtyBitSink sink = this.ephemera$dirtySink;
		if (sink != null) {
			sink.ephemera$setSlotDirty(this.ephemera$dirtySlot, true);
		}
	}

	@Inject(method = "setNotDirty()V", at = @At("TAIL"))
	private void ephemera$onSetNotDirty(CallbackInfo ci) {
		SectionDirtyBitSink sink = this.ephemera$dirtySink;
		if (sink != null) {
			sink.ephemera$setSlotDirty(this.ephemera$dirtySlot, false);
		}
	}

	@Inject(method = "setSectionNode(J)V", at = @At("TAIL"))
	private void ephemera$onReassignNode(long sectionNode, CallbackInfo ci) {
		if (this.isDirty) {
			TerrainTopology.bumpDirtySections();
			SectionDirtyBitSink sink = this.ephemera$dirtySink;
			if (sink != null) {
				sink.ephemera$setSlotDirty(this.ephemera$dirtySlot, true);
			}
		}
	}
}
