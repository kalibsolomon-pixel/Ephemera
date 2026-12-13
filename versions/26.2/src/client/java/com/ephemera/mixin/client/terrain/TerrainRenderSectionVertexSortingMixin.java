package com.ephemera.mixin.client.terrain;

import com.ephemera.core.visuals.ChunkFadeMath;
import com.ephemera.render.terrain.FastVertexSorting;
import com.ephemera.render.terrain.SectionBuildOrder;
import com.ephemera.render.terrain.SectionMeshRenderCache;
import com.ephemera.render.terrain.SectionMeshSwapHook;
import com.ephemera.render.terrain.TerrainFeatures;
import com.ephemera.render.terrain.TerrainTopology;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.VertexSorting;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Swaps the translucent section sorter for the stable radix sorter, caches
 * {@code uploadedTime + fadeDuration}, computes the (eased) fade visibility without going
 * through {@code getVisibility}, mirrors the active {@link SectionMeshRenderCache}
 * and block-entity presence flag (while leaving {@code getSectionMesh()} untouched for
 * vanilla {@code SectionOcclusionGraph} CAS visibility), and bumps {@link TerrainTopology}
 * whenever the section's mesh changes.
 */
@Mixin(SectionRenderDispatcher.RenderSection.class)
public abstract class TerrainRenderSectionVertexSortingMixin implements SectionMeshSwapHook {
	@Shadow @Final public AtomicReference<SectionMesh> sectionMesh;
	@Shadow private long uploadedTime;
	@Shadow private long fadeDuration;

	@Unique private long ephemera$fadeEndMs;
	@Unique private volatile @Nullable SectionMeshRenderCache ephemera$compiledCache;
	@Unique private volatile boolean ephemera$hasBlockEntities;
	@Unique private long ephemera$publishedThrough; // guarded by sectionMesh

	/** Returning the incoming mesh means the swap was rejected. Skip graph and fade updates too. */
	@Inject(method = "setSectionMesh", cancellable = true,
		at = @At(value = "INVOKE", target = "Ljava/util/function/Consumer;accept(Ljava/lang/Object;)V"))
	private void ephemera$skipRejectedUpdate(SectionMesh incoming, CallbackInfoReturnable<SectionMesh> cir,
			@Local(ordinal = 1) SectionMesh retired) {
		if (incoming == retired) cir.setReturnValue(retired);
	}

	@Unique
	private static long ephemera$saturatingAdd(long base, long delta) {
		if (delta <= 0L) {
			return base;
		}
		return base > Long.MAX_VALUE - delta ? Long.MAX_VALUE : base + delta;
	}

	@Inject(method = "<init>", at = @At("TAIL"))
	private void ephemera$initFadeEnd(CallbackInfo ci) {
		this.ephemera$fadeEndMs = ephemera$saturatingAdd(this.uploadedTime, this.fadeDuration);
		synchronized (this.sectionMesh) {
			SectionMesh cur = this.sectionMesh.get();
			this.ephemera$compiledCache = cur instanceof SectionMeshRenderCache cache ? cache : null;
			this.ephemera$hasBlockEntities = cur != null && !cur.getRenderableBlockEntities().isEmpty();
		}
	}

	/**
	 * Serializes {@code sectionMesh.getAndSet(...)} with mirror publication across both
	 * {@code setSectionMesh} (compile workers) and {@code reset} (render thread) so a stale
	 * reset can never overwrite a newer block-entity flag, while bracketing the publish with
	 * {@link TerrainTopology#beginBlockEntityPublish()} so concurrent extractors fall back to
	 * live mesh scans until the epoch bump completes.
	 */
	@WrapOperation(
		method = {"setSectionMesh", "reset"},
		at = @At(
			value = "INVOKE",
			target = "Ljava/util/concurrent/atomic/AtomicReference;getAndSet(Ljava/lang/Object;)Ljava/lang/Object;"
		)
	)
	private Object ephemera$publishSectionMesh(
		AtomicReference<SectionMesh> ref,
		Object newMeshObj,
		Operation<Object> original
	) {
		if (ref != this.sectionMesh) {
			return original.call(ref, newMeshObj);
		}
		SectionMesh newMesh = (SectionMesh) newMeshObj;
		SectionMeshRenderCache newCache = newMesh instanceof SectionMeshRenderCache cache ? cache : null;
		boolean newHasBe = newMesh != null && !newMesh.getRenderableBlockEntities().isEmpty();
		TerrainTopology.beginBlockEntityPublish();
		try {
			SectionMesh prev;
			synchronized (this.sectionMesh) {
				long id = newMesh instanceof SectionBuildOrder.Tagged tagged ? tagged.ephemera$buildId() : 0;
				if (SectionBuildOrder.stale(ephemera$publishedThrough, id)) {
					// The caller releases the returned mesh. Retire the late upload
					// without disturbing the live draw list or its block entities.
					return newMesh;
				}
				prev = (SectionMesh) original.call(ref, newMeshObj);
				ephemera$publishedThrough = id != 0 ? id : SectionBuildOrder.resetThrough();
				this.ephemera$compiledCache = newCache;
				this.ephemera$hasBlockEntities = newHasBe;
			}
			boolean prevHasBe = prev != null && !prev.getRenderableBlockEntities().isEmpty();
			if (prevHasBe || newHasBe) {
				TerrainTopology.bumpBlockEntityMeshes();
			}
			TerrainTopology.bumpTopology();
			return prev;
		} finally {
			TerrainTopology.endBlockEntityPublish();
		}
	}

	@Inject(method = "setSectionMesh", at = @At("RETURN"))
	private void ephemera$refreshFadeEndOnSwap(SectionMesh mesh, CallbackInfoReturnable<SectionMesh> cir) {
		this.ephemera$fadeEndMs = ephemera$saturatingAdd(this.uploadedTime, this.fadeDuration);
	}

	@Inject(method = {"reset", "setFadeDuration"}, at = @At("RETURN"))
	private void ephemera$refreshFadeEnd(CallbackInfo ci) {
		this.ephemera$fadeEndMs = ephemera$saturatingAdd(this.uploadedTime, this.fadeDuration);
	}

	@Override
	public long ephemera$fadeEndMs() {
		return this.ephemera$fadeEndMs;
	}

	@Override
	public float ephemera$visibility(long now, boolean smoothChunkFade) {
		long duration = this.fadeDuration;
		if (duration <= 0L) {
			return 1.0f;
		}
		long elapsed = now - this.uploadedTime;
		if (elapsed <= 0L) {
			return 0.0f;
		}
		if (elapsed >= duration) {
			return 1.0f;
		}
		float linear = (float) elapsed / (float) duration;
		if (smoothChunkFade && linear > 0.0f && linear < 1.0f) {
			return ChunkFadeMath.easeOutCubic(linear);
		}
		return linear;
	}

	@Override
	public @Nullable SectionMeshRenderCache ephemera$compiledCache() {
		return this.ephemera$compiledCache;
	}

	@Override
	public boolean ephemera$hasBlockEntities() {
		return this.ephemera$hasBlockEntities;
	}

	@WrapOperation(
		method = "createVertexSorting",
		at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/VertexSorting;byDistance(FFF)Lcom/mojang/blaze3d/vertex/VertexSorting;")
	)
	private VertexSorting ephemera$radixSorting(float x, float y, float z, Operation<VertexSorting> original) {
		if (TerrainFeatures.fastTranslucentSort()) {
			try {
				return FastVertexSorting.forCurrentThread(x, y, z);
			} catch (Throwable t) {
				TerrainFeatures.disableSort(t);
			}
		}
		return original.call(x, y, z);
	}
}
