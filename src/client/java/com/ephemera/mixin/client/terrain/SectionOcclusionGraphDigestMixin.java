package com.ephemera.mixin.client.terrain;

import com.ephemera.render.terrain.TerrainTopology;
import net.minecraft.client.renderer.SectionOcclusionGraph;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.culling.Frustum;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.List;

/**
 * Maintains a rolling content digest of the freshly refilled {@code visibleSections} list as
 * {@code applyFrustum}'s octree visitor appends each section (the first {@code List.add} in
 * {@code lambda$addSectionsInFrustum$0}; the second appends {@code nearbyVisibleSections} and is
 * intentionally not digested). Two independent 64-bit rolled mixes over the packed section node
 * (~2 ALU ops per appended section inside work vanilla already does) let the extractor's
 * clean-frame skip compare list content across frames instead of the per-refill epoch, which
 * {@code clearVisibleSections} bumps on every quantized-rotation frame even when the visible set
 * is content-identical — re-enabling the full 2,000+-section dirty walk exactly on camera-flick
 * frames. Digests hash the packed node (never object identity: {@code RotatingSectionStorage}
 * recycles {@code RenderSection} instances in place via {@code setSectionNode}).
 *
 * <p>A plain {@code @Redirect} rather than {@code @WrapOperation}: the wrapper allocated an
 * {@code Operation} plus a varargs {@code Object[]} per appended section on every camera move
 * (~41 MB in JFR). The lambda and both {@code List.add} sites are byte-identical in 26.2 and 26.3.
 */
@Mixin(SectionOcclusionGraph.class)
public abstract class SectionOcclusionGraphDigestMixin {
	@Unique
	private static final ThreadLocal<Frustum> EPHEMERA$OFFSET_FRUSTUM = new ThreadLocal<>();

	/**
	 * Reuses a per-thread {@link Frustum} inside {@code offsetFrustum} (called synchronously by
	 * {@code addSectionsInFrustum} on the render thread and {@code runPartialUpdate} on the graph
	 * worker), eliminating ~17 MB / 8 s of {@code Frustum}/{@code FrustumIntersection}/{@code Matrix4f}
	 * allocations while {@link FrustumFastMixin}'s {@code set} hook keeps cached planes in sync.
	 */
	@Redirect(
		method = "offsetFrustum",
		at = @At(
			value = "NEW",
			target = "(Lnet/minecraft/client/renderer/culling/Frustum;)Lnet/minecraft/client/renderer/culling/Frustum;"
		)
	)
	private static Frustum ephemera$reuseOffsetFrustum(Frustum source) {
		Frustum reused = EPHEMERA$OFFSET_FRUSTUM.get();
		if (reused == null) {
			reused = new Frustum(source);
			EPHEMERA$OFFSET_FRUSTUM.set(reused);
		} else {
			reused.set(source);
		}
		return reused;
	}

	@Redirect(
		method = "lambda$addSectionsInFrustum$0",
		at = @At(
			value = "INVOKE",
			target = "Ljava/util/List;add(Ljava/lang/Object;)Z",
			ordinal = 0
		)
	)
	@SuppressWarnings({"rawtypes", "unchecked"})
	private static boolean ephemera$digestVisibleAppend(List visible, Object section) {
		long node = section instanceof SectionRenderDispatcher.RenderSection render ? render.getSectionNode() : 0L;
		TerrainTopology.visibleSectionsDigest1 = TerrainTopology.visibleSectionsDigest1 * 0x9E3779B97F4A7C15L + node;
		TerrainTopology.visibleSectionsDigest2 = (TerrainTopology.visibleSectionsDigest2 ^ Long.rotateLeft(node, 31)) * 0xFF51AFD7ED558CCDL;
		TerrainTopology.visibleSectionsDigestSize++;
		return visible.add(section);
	}
}
