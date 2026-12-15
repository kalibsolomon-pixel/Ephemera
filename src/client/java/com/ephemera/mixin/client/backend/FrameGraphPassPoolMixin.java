package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.FrameGraphPool;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Borrows {@code FrameGraphBuilder$Pass}'s 3 {@link BitSet}s and 2 {@link ArrayList}s from
 * {@link FrameGraphPool} on the render thread and returns them when {@code FrameGraphBuilder.execute()}
 * finishes, eliminating ~75 per-frame allocations on both MC 26.2 and MC 26.3.
 */
@Mixin(targets = "com.mojang.blaze3d.framegraph.FrameGraphBuilder$Pass")
abstract class FrameGraphPassPoolMixin implements FrameGraphPool.ReleasablePass {
	@Shadow @Final @Mutable private List<?> writesFrom;
	@Shadow @Final @Mutable private BitSet requiredResourceIds;
	@Shadow @Final @Mutable private BitSet requiredPassIds;
	@Shadow @Final @Mutable private List<?> resourcesToAcquire;
	@Shadow @Final @Mutable private BitSet resourcesToRelease;

	@Unique private boolean ephemera$pooled;

	@Redirect(method = "<init>", at = @At(value = "NEW", target = "()Ljava/util/ArrayList;"))
	private ArrayList<?> ephemera$borrowPassList() {
		if (FrameGraphPool.isRenderThread()) {
			this.ephemera$pooled = true;
			return FrameGraphPool.borrowList();
		}
		return new ArrayList<>();
	}

	@Redirect(method = "<init>", at = @At(value = "NEW", target = "()Ljava/util/BitSet;"))
	private BitSet ephemera$borrowPassBitSet() {
		if (FrameGraphPool.isRenderThread()) {
			this.ephemera$pooled = true;
			return FrameGraphPool.borrowBitSet();
		}
		return new BitSet();
	}

	@Override
	public void ephemera$recyclePassCollections() {
		if (!this.ephemera$pooled || !FrameGraphPool.isRenderThread()) {
			return;
		}
		this.ephemera$pooled = false;
		List<?> wf = this.writesFrom;
		List<?> acq = this.resourcesToAcquire;
		BitSet reqRes = this.requiredResourceIds;
		BitSet reqPass = this.requiredPassIds;
		BitSet relRes = this.resourcesToRelease;
		this.writesFrom = List.of();
		this.resourcesToAcquire = List.of();
		this.requiredResourceIds = null;
		this.requiredPassIds = null;
		this.resourcesToRelease = null;
		FrameGraphPool.recycleList(wf);
		FrameGraphPool.recycleList(acq);
		FrameGraphPool.recycleBitSet(reqRes);
		FrameGraphPool.recycleBitSet(reqPass);
		FrameGraphPool.recycleBitSet(relRes);
	}
}
