package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.StagedDrawExecuteInfoCache;
import com.ephemera.render.backend.StagedDrawFactory;
import com.ephemera.render.backend.StagedDrawSlicePool;
import com.ephemera.render.backend.StagedDrawVersionedAccess;
import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexSorting;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Recycles {@code StagedVertexBuffer$Draw} instances in FIFO order per {@link StagedVertexBuffer}
 * on the render thread across {@code endDraw()} boundaries (up to 256 draws), eliminating
 * per-frame {@code StagedVertexBuffer$Draw} heap churn and preserving deterministic draw identity
 * so {@code GuiRenderer$Draw} and 4-slot {@code ExecuteInfo} caches hit across frames.
 */
@Mixin(StagedVertexBuffer.class)
abstract class StagedVertexBufferDrawPoolMixin {
	@Unique private static final int EPHEMERA$MAX_POOLED_DRAWS = 256;

	@Shadow @Final private List<StagedVertexBuffer.Draw> draws;

	@Unique private final ArrayList<StagedVertexBuffer.Draw> ephemera$drawPool = new ArrayList<>(32);
	@Unique private int ephemera$poolCursor;
	@Unique private boolean ephemera$poolActive;

	@Redirect(method = "<init>", at = @At(value = "NEW", target = "()Ljava/util/ArrayList;"))
	private ArrayList<StagedVertexBuffer.Draw> ephemera$presizeDrawsList() {
		return new ArrayList<>(32);
	}

	@Redirect(
		method = "appendDraw(Lcom/mojang/blaze3d/vertex/VertexFormat;Lcom/mojang/blaze3d/PrimitiveTopology;Lcom/mojang/blaze3d/vertex/VertexSorting;)Lnet/minecraft/client/renderer/StagedVertexBuffer$Draw;",
		at = @At(value = "NEW", target = "net/minecraft/client/renderer/StagedVertexBuffer$Draw")
	)
	private StagedVertexBuffer.Draw ephemera$reuseOrCreateDraw(
		VertexFormat format,
		PrimitiveTopology topology,
		VertexSorting quadSorting
	) {
		if (!RenderSystem.isOnRenderThread()) {
			return ephemera$newVanillaDraw(format, topology, quadSorting);
		}
		if (!this.ephemera$poolActive) {
			this.ephemera$poolActive = true;
			this.ephemera$poolCursor = 0;
		}
		int idx = this.ephemera$poolCursor;
		if (idx < this.ephemera$drawPool.size()) {
			StagedVertexBuffer.Draw reused = this.ephemera$drawPool.get(idx);
			if (reused instanceof StagedDrawExecuteInfoCache cache && reused instanceof StagedDrawVersionedAccess ver) {
				this.ephemera$poolCursor = idx + 1;
				ver.ephemera$setFormatAndTopology(format, topology);
				cache.ephemera$prepareForReuse(quadSorting);
				return reused;
			}
		}
		StagedVertexBuffer.Draw fresh = ephemera$newVanillaDraw(format, topology, quadSorting);
		if (idx == this.ephemera$drawPool.size() && idx < EPHEMERA$MAX_POOLED_DRAWS
				&& fresh instanceof StagedDrawExecuteInfoCache && fresh instanceof StagedDrawVersionedAccess) {
			this.ephemera$drawPool.add(fresh);
			this.ephemera$poolCursor = idx + 1;
		}
		return fresh;
	}

	@Unique
	private static StagedVertexBuffer.Draw ephemera$newVanillaDraw(
		VertexFormat format,
		PrimitiveTopology topology,
		VertexSorting quadSorting
	) {
		return StagedDrawFactory.create(format, topology, quadSorting);
	}

	@Inject(method = "endDraw", at = @At("HEAD"))
	private void ephemera$recycleDrawsOnEndDraw(CallbackInfo ci) {
		int n = this.draws.size();
		if (n == 0) {
			return;
		}
		for (int i = 0; i < n; i++) {
			StagedVertexBuffer.Draw draw = this.draws.get(i);
			if (draw instanceof StagedDrawExecuteInfoCache cache && draw instanceof StagedDrawVersionedAccess ver) {
				cache.ephemera$resetForPool();
				ver.ephemera$clearFormatAndTopology();
			} else if (draw instanceof StagedDrawSlicePool.ReleasableDraw releasable) {
				releasable.ephemera$releaseSliceList();
			}
		}
		this.ephemera$poolCursor = 0;
		this.ephemera$poolActive = false;
	}

	@Inject(method = "close", at = @At("HEAD"))
	private void ephemera$clearDrawPoolOnClose(CallbackInfo ci) {
		for (int i = 0, n = this.ephemera$drawPool.size(); i < n; i++) {
			StagedVertexBuffer.Draw draw = this.ephemera$drawPool.get(i);
			if (draw instanceof StagedDrawExecuteInfoCache cache) {
				cache.ephemera$clearExecuteInfoCache();
				cache.ephemera$resetForPool();
			}
			if (draw instanceof StagedDrawVersionedAccess ver) {
				ver.ephemera$clearFormatAndTopology();
			}
		}
		this.ephemera$drawPool.clear();
		this.ephemera$poolCursor = 0;
		this.ephemera$poolActive = false;
	}
}
