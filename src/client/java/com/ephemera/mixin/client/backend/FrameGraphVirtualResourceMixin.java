package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.FrameGraphPool;
import com.mojang.blaze3d.framegraph.FrameGraphBuilder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Remembers each {@code FrameGraphBuilder$VirtualResource}'s version-0 handle (zero-allocation via
 * {@code PUTFIELD} redirect) so {@code FrameGraphResourcesMixin} can walk its exact
 * {@code aliasedBy} chain at the end of {@code FrameGraphBuilder.execute()} (nesting-safe across
 * graphs).
 */
@Mixin(targets = "com.mojang.blaze3d.framegraph.FrameGraphBuilder$VirtualResource")
abstract class FrameGraphVirtualResourceMixin implements FrameGraphPool.ResourceHandleRoot {
	@Shadow public FrameGraphBuilder.Handle<?> handle;

	@Unique private FrameGraphPool.ReleasableHandle ephemera$initialHandle;

	@Redirect(
		method = "<init>",
		at = @At(
			value = "FIELD",
			target = "Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder$VirtualResource;handle:Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder$Handle;",
			opcode = 181 /* PUTFIELD */
		)
	)
	private void ephemera$rememberInitialHandle(@Coerce Object instance, FrameGraphBuilder.Handle<?> initial) {
		this.handle = initial;
		if ((Object) initial instanceof FrameGraphPool.ReleasableHandle h) {
			this.ephemera$initialHandle = h;
		}
	}

	@Override
	public FrameGraphPool.ReleasableHandle ephemera$initialHandle() {
		FrameGraphPool.ReleasableHandle h = this.ephemera$initialHandle;
		this.ephemera$initialHandle = null;
		return h;
	}
}
