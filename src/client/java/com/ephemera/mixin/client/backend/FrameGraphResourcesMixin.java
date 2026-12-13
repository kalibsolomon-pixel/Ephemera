package com.ephemera.mixin.client.backend;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.mojang.blaze3d.framegraph.FrameGraphBuilder;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/** Keep the graph's dependency ordering and all nonempty resource lifetimes in vanilla. */
@Mixin(FrameGraphBuilder.class)
abstract class FrameGraphResourcesMixin {
	@Shadow @Final private List<?> internalResources;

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
}
