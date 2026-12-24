package com.ephemera.mixin.client.terrain;

import com.ephemera.EphemeraCommon;
import com.ephemera.render.terrain.FlatGraphAccess;
import com.ephemera.render.terrain.FlatSectionGraph;
import com.ephemera.render.terrain.RotatingSectionStorageFastAccess;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import it.unimi.dsi.fastutil.longs.LongCollection;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.client.renderer.Octree;
import net.minecraft.client.renderer.SectionOcclusionGraph;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

@Mixin(SectionOcclusionGraph.class)
abstract class SectionOcclusionGraphFlatMixin implements FlatGraphAccess {
	@Shadow private boolean needsFullUpdate;
	@Shadow @Final private AtomicBoolean needsFrustumUpdate;
	@Shadow @Final private LongOpenHashSet emptySections;
	@Shadow @Final private LongOpenHashSet loadedChunks;
	@Shadow private static Frustum offsetFrustum(Frustum frustum) { throw new AssertionError(); }
	@Shadow private void scheduleFullUpdate(CameraRenderState camera) { throw new AssertionError(); }
	@Shadow private void runPartialUpdate(CameraRenderState camera, LongSet loadedExpected) { throw new AssertionError(); }
	@Unique private volatile FlatSectionGraph ephemera$graph;
	@Unique private FlatSectionGraph ephemera$pendingReuse;

	@Override
	public FlatSectionGraph ephemera$flatGraph() {
		return ephemera$graph;
	}

	@Unique
	private static RotatingSectionStorageFastAccess ephemera$storageFor(ViewArea area) {
		var cfg = EphemeraCommon.config();
		if (cfg.terrainFastOcclusionGraph && cfg.terrainAsyncGraphUpdates && cfg.terrainFastFrustumAndGrid
				&& area instanceof ViewAreaStorageAccessor view
				&& (Object) view.ephemera$sectionStorage() instanceof RotatingSectionStorageFastAccess storage
				&& storage.ephemera$values() != null) {
			return storage;
		}
		return null;
	}

	@Inject(method = "waitAndReset", at = @At("HEAD"))
	private void ephemera$close(ViewArea area, CallbackInfo ci) {
		// Clean up any stalled reuse candidate if a previous vanilla waitAndReset threw.
		FlatSectionGraph stale = ephemera$pendingReuse;
		ephemera$pendingReuse = null;
		if (stale != null) stale.close();

		FlatSectionGraph old = ephemera$graph;
		ephemera$graph = null;
		if (old == null) return;
		if (ephemera$storageFor(area) != null && old.cancelForReset()) {
			// Hold the parked worker until vanilla waitAndReset completes cleanly at RETURN.
			ephemera$pendingReuse = old;
			return;
		}
		old.close();
	}

	@Inject(method = "waitAndReset", at = @At("RETURN"))
	private void ephemera$attach(ViewArea area, CallbackInfo ci) {
		FlatSectionGraph pending = ephemera$pendingReuse;
		ephemera$pendingReuse = null;
		RotatingSectionStorageFastAccess storage = ephemera$storageFor(area);
		if (storage == null) {
			if (pending != null) pending.close();
			return;
		}
		if (pending != null) {
			if (pending.finishReset(storage)) {
				ephemera$graph = pending;
				return;
			}
			pending.close();
		}
		ephemera$graph = new FlatSectionGraph((SectionOcclusionGraph) (Object) this, storage);
	}

	// Keep the vanilla load/empty diffs, camera-capture check and movement/FOV/smartCull invalidation.
	@Redirect(method = "update", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/SectionOcclusionGraph;scheduleFullUpdate(Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V"))
	private void ephemera$full(SectionOcclusionGraph owner, CameraRenderState camera) {
		if (ephemera$graph == null) scheduleFullUpdate(camera);
	}

	@Redirect(method = "update", at = @At(value = "INVOKE",
		target = "Lnet/minecraft/client/renderer/SectionOcclusionGraph;runPartialUpdate(Lnet/minecraft/client/renderer/state/level/CameraRenderState;Lit/unimi/dsi/fastutil/longs/LongSet;)V"))
	private void ephemera$update(SectionOcclusionGraph owner, CameraRenderState camera, LongSet loadedExpected) {
		FlatSectionGraph graph = ephemera$graph;
		if (graph == null) {
			runPartialUpdate(camera, loadedExpected);
			return;
		}
		try {
			needsFullUpdate = graph.update(camera, needsFullUpdate, loadedExpected,
				emptySections, loadedChunks, needsFrustumUpdate);
		} catch (RuntimeException | LinkageError e) {
			ephemera$graph = null;
			graph.close();
			needsFullUpdate = true;
			EphemeraCommon.LOGGER.warn("Falling back to vanilla section visibility", e);
			scheduleFullUpdate(camera);
			runPartialUpdate(camera, loadedExpected);
		}
	}

	// Do not cancel schedulePropagationFrom. 26.3+ also retires transient blocks here.
	@Redirect(method = "schedulePropagationFrom", require = 2, at = @At(value = "INVOKE",
		target = "Ljava/util/concurrent/BlockingQueue;add(Ljava/lang/Object;)Z"))
	private boolean ephemera$queue(BlockingQueue<RenderSection> queue, Object value) {
		FlatSectionGraph graph = ephemera$graph;
		if (graph == null) return queue.add((RenderSection) value);
		graph.schedule((RenderSection) value);
		return true;
	}

	@ModifyReturnValue(method = "expectedChunks", at = @At("RETURN"))
	private LongCollection ephemera$expected(LongCollection original) {
		FlatSectionGraph graph = ephemera$graph;
		return graph != null ? graph.expectedChunks() : original;
	}

	@Inject(method = "addSectionsInFrustum", at = @At("HEAD"), cancellable = true)
	private void ephemera$collect(Frustum frustum, List<RenderSection> visible, List<RenderSection> nearby, CallbackInfo ci) {
		FlatSectionGraph graph = ephemera$graph;
		if (graph != null) {
			graph.append(offsetFrustum(frustum), visible, nearby);
			ci.cancel();
		}
	}

	@Inject(method = "getNode", at = @At("HEAD"), cancellable = true)
	private void ephemera$node(RenderSection section, CallbackInfoReturnable<SectionOcclusionGraph.Node> cir) {
		FlatSectionGraph graph = ephemera$graph;
		if (graph != null) cir.setReturnValue(graph.debugNode(section));
	}

	@Inject(method = "getOctree", at = @At("HEAD"), cancellable = true)
	private void ephemera$tree(CallbackInfoReturnable<Octree> cir) {
		FlatSectionGraph graph = ephemera$graph;
		if (graph != null) cir.setReturnValue(graph.debugTree());
	}
}
