package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.FrameGraphPool;
import com.mojang.blaze3d.framegraph.FrameGraphBuilder;
import java.util.BitSet;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Borrows {@code FrameGraphBuilder$Handle#readBy} from {@link FrameGraphPool} on the render thread
 * and returns it when the owning {@code FrameGraphBuilder.execute()} finishes, eliminating per-handle
 * {@link BitSet} + {@code long[]} allocations across both MC 26.2 and MC 26.3.
 */
@Mixin(FrameGraphBuilder.Handle.class)
abstract class FrameGraphHandlePoolMixin implements FrameGraphPool.ReleasableHandle {
	@Shadow @Final @Mutable private BitSet readBy;
	@Shadow private FrameGraphBuilder.Handle<?> aliasedBy;

	@Unique private boolean ephemera$pooled;

	@Redirect(method = "<init>", at = @At(value = "NEW", target = "()Ljava/util/BitSet;"))
	private BitSet ephemera$borrowHandleBitSet() {
		if (FrameGraphPool.isRenderThread()) {
			this.ephemera$pooled = true;
			return FrameGraphPool.borrowBitSet();
		}
		return new BitSet();
	}

	@Override
	public FrameGraphPool.ReleasableHandle ephemera$nextAliasedHandle() {
		return (Object) this.aliasedBy instanceof FrameGraphPool.ReleasableHandle next ? next : null;
	}

	@Override
	public void ephemera$recycleHandleBitSet() {
		if (!this.ephemera$pooled || !FrameGraphPool.isRenderThread()) {
			return;
		}
		this.ephemera$pooled = false;
		BitSet bs = this.readBy;
		this.readBy = null;
		FrameGraphPool.recycleBitSet(bs);
	}
}
