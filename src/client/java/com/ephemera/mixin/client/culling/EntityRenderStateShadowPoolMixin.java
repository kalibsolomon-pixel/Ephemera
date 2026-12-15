package com.ephemera.mixin.client.culling;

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
 * reference can alias a pooled list.
 */
@Mixin(EntityRenderState.class)
abstract class EntityRenderStateShadowPoolMixin implements ShadowPiecesListPool.Releasable {
	@Shadow @Final @Mutable public List<EntityRenderState.ShadowPiece> shadowPieces;

	@Unique private boolean ephemera$shadowListPooled;

	@Redirect(method = "<init>", at = @At(value = "NEW", target = "()Ljava/util/ArrayList;"))
	private ArrayList<EntityRenderState.ShadowPiece> ephemera$borrowShadowPiecesList() {
		if (ShadowPiecesListPool.isRenderThread()) {
			this.ephemera$shadowListPooled = true;
			return ShadowPiecesListPool.borrow();
		}
		return new ArrayList<>();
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
