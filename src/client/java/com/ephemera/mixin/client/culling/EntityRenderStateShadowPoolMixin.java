package com.ephemera.mixin.client.culling;

import com.ephemera.render.culling.RenderStatePool;
import com.ephemera.render.culling.ShadowPiecesListPool;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Borrows {@link EntityRenderState#shadowPieces} from {@link ShadowPiecesListPool} on the render
 * thread and detaches the field to {@code List.of()} when recycled at frame reset so no stale
 * reference can alias a pooled list. When {@link RenderStatePool} claims the entire state for
 * reuse, ownership transfers to {@link RenderStatePool} so the backing {@code ArrayList} stays
 * attached and is cleared in place.
 */
@Mixin(EntityRenderState.class)
abstract class EntityRenderStateShadowPoolMixin implements ShadowPiecesListPool.Releasable, RenderStatePool.EntityStatePoolOwnership {
	@Shadow @Final @Mutable public List<EntityRenderState.ShadowPiece> shadowPieces;

	@Unique private boolean ephemera$shadowListPooled;
	@Unique private boolean ephemera$poolable;

	@Redirect(method = "<init>", at = @At(value = "NEW", target = "()Ljava/util/ArrayList;"))
	private ArrayList<EntityRenderState.ShadowPiece> ephemera$borrowShadowPiecesList() {
		if (ShadowPiecesListPool.isRenderThread()) {
			this.ephemera$shadowListPooled = true;
			return ShadowPiecesListPool.borrow();
		}
		return new ArrayList<>(16);
	}

	@Override
	public void ephemera$allowPooling() {
		this.ephemera$poolable = true;
	}

	@Override
	public boolean ephemera$claimForRenderStatePool() {
		if (!this.ephemera$poolable || !(this.shadowPieces instanceof ArrayList<?>)) {
			return false;
		}
		// Transfer list ownership to the pooled EntityRenderState so ShadowPiecesListPool never detaches it.
		this.ephemera$shadowListPooled = false;
		return true;
	}

	@Override
	public void ephemera$releaseShadowPieces() {
		if (this.ephemera$shadowListPooled && ShadowPiecesListPool.isRenderThread()) {
			this.ephemera$shadowListPooled = false;
			List<EntityRenderState.ShadowPiece> list = this.shadowPieces;
			this.shadowPieces = List.of();
			ShadowPiecesListPool.recycle(list);
		}
	}
}
