package com.ephemera.mixin.client.engine;

import com.ephemera.render.engine.RenderTypeGroupResettable;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Pre-sizes {@code RenderTypeFeatureRenderer$Group}'s {@code draws} and {@code drawRenderTypes}
 * lists to capacity 8 and exposes {@link RenderTypeGroupResettable} so
 * {@link RenderTypeFeatureRendererPoolMixin} can recycle group instances across frames.
 */
@Mixin(RenderTypeFeatureRenderer.Group.class)
abstract class RenderTypeFeatureRendererGroupFastMixin implements RenderTypeGroupResettable {
	@Unique private static final int EPHEMERA$MAX_RETAINED_DRAWS = 64;

	@Shadow @Final @Mutable private StagedVertexBuffer stagedBuffer;
	@Shadow @Final @Mutable private boolean canReorder;
	@Shadow @Final private List<StagedVertexBuffer.Draw> draws;
	@Shadow @Final private List<PreparedRenderType> drawRenderTypes;
	@Shadow private RenderType lastRenderType;
	@Shadow private StagedVertexBuffer.Draw lastDraw;

	@Redirect(
		method = "<init>",
		at = @At(value = "NEW", target = "()Ljava/util/ArrayList;")
	)
	private static ArrayList<?> ephemera$presizeGroupLists() {
		return new ArrayList<>(8);
	}

	@Override
	public void ephemera$reset(StagedVertexBuffer stagedBuffer, boolean canReorder) {
		this.stagedBuffer = stagedBuffer;
		this.canReorder = canReorder;
		if (!this.draws.isEmpty()) {
			this.draws.clear();
		}
		if (!this.drawRenderTypes.isEmpty()) {
			this.drawRenderTypes.clear();
		}
		this.lastRenderType = null;
		this.lastDraw = null;
	}

	@Override
	public boolean ephemera$tryRelease() {
		boolean retainable = this.draws.size() <= EPHEMERA$MAX_RETAINED_DRAWS
			&& this.drawRenderTypes.size() <= EPHEMERA$MAX_RETAINED_DRAWS;
		this.stagedBuffer = null;
		this.canReorder = false;
		this.draws.clear();
		this.drawRenderTypes.clear();
		this.lastRenderType = null;
		this.lastDraw = null;
		return retainable;
	}
}
