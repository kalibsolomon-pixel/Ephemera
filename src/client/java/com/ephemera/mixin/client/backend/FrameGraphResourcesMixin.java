package com.ephemera.mixin.client.backend;

import com.ephemera.render.backend.FrameGraphPool;
import com.ephemera.render.backend.GlDxgiAsyncPresenter;
import com.ephemera.render.pacing.FrameStallDiagnostics;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.mojang.blaze3d.framegraph.FrameGraphBuilder;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Keep the graph's dependency ordering and all nonempty resource lifetimes in vanilla, while
 * pooling render-thread {@link ArrayList} and {@link java.util.BitSet} allocations across frames.
 */
@Mixin(FrameGraphBuilder.class)
abstract class FrameGraphResourcesMixin {
	@Shadow @Final @Mutable private List<?> internalResources;
	@Shadow @Final @Mutable private List<?> externalResources;
	@Shadow @Final @Mutable private List<?> passes;

	@Unique private boolean ephemera$graphPooled;
	@Unique private long ephemera$passStart;

	// Keep the timer on the builder so a nested graph cannot overwrite its parent's start.
	@ModifyArg(method = "execute(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder$Inspector;)V",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder$Inspector;beforeExecutePass(Ljava/lang/String;)V"),
		index = 0, require = 0)
	private String ephemera$startPass(String name) {
		ephemera$passStart = ephemera$graphPooled && FrameStallDiagnostics.isEnabled()
			&& GlDxgiAsyncPresenter.ownsCurrentFrame() ? System.nanoTime() : 0L;
		return name;
	}

	@ModifyArg(method = "execute(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder$Inspector;)V",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder$Inspector;afterExecutePass(Ljava/lang/String;)V"),
		index = 0, require = 0)
	private String ephemera$endPass(String name) {
		if (ephemera$passStart != 0L) {
			FrameStallDiagnostics.recordGraphPass(name, System.nanoTime() - ephemera$passStart);
			ephemera$passStart = 0L;
		}
		return name;
	}

	@Redirect(method = "<init>", at = @At(value = "NEW", target = "()Ljava/util/ArrayList;"))
	private ArrayList<?> ephemera$borrowGraphList() {
		if (FrameGraphPool.isRenderThread()) {
			this.ephemera$graphPooled = true;
			return FrameGraphPool.borrowList();
		}
		return new ArrayList<>();
	}

	// Graphs using only imported targets have no first or last internal resource users to find.
	@WrapWithCondition(
		method = "execute(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder$Inspector;)V",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder;assignResourceLifetimes(Ljava/util/Collection;)V"))
	private boolean ephemera$needsLifetimes(FrameGraphBuilder graph, Collection<?> passes) {
		return !internalResources.isEmpty();
	}

	// Only substitute the read in the acquisition loop. Collections.emptyList() shares an empty
	// iterator, saving one ArrayList iterator per empty pass. The pass keeps its own mutable list.
	@ModifyExpressionValue(
		method = "execute(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder$Inspector;)V",
		at = @At(value = "FIELD", target = "Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder$Pass;resourcesToAcquire:Ljava/util/List;"))
	private List<?> ephemera$acquisitions(List<?> resources) {
		return resources.isEmpty() ? Collections.emptyList() : resources;
	}

	@Inject(
		method = "execute(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder$Inspector;)V",
		at = @At("RETURN")
	)
	private void ephemera$recycleGraphCollections(CallbackInfo ci) {
		if (!this.ephemera$graphPooled || !FrameGraphPool.isRenderThread()) {
			return;
		}
		this.ephemera$graphPooled = false;
		List<?> passList = this.passes;
		for (int i = 0, n = passList.size(); i < n; i++) {
			if (passList.get(i) instanceof FrameGraphPool.ReleasablePass pass) {
				pass.ephemera$recyclePassCollections();
			}
		}
		List<?> internals = this.internalResources;
		List<?> externals = this.externalResources;
		ephemera$recycleResourceHandles(internals);
		ephemera$recycleResourceHandles(externals);
		this.passes = List.of();
		this.internalResources = List.of();
		this.externalResources = List.of();
		FrameGraphPool.recycleList(passList);
		FrameGraphPool.recycleList(internals);
		FrameGraphPool.recycleList(externals);
	}

	@Unique
	private static void ephemera$recycleResourceHandles(List<?> resources) {
		for (int i = 0, n = resources.size(); i < n; i++) {
			if (resources.get(i) instanceof FrameGraphPool.ResourceHandleRoot root) {
				FrameGraphPool.ReleasableHandle h = root.ephemera$initialHandle();
				while (h != null) {
					FrameGraphPool.ReleasableHandle next = h.ephemera$nextAliasedHandle();
					h.ephemera$recycleHandleBitSet();
					h = next;
				}
			}
		}
	}
}
