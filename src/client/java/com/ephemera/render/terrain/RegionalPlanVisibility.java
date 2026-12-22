package com.ephemera.render.terrain;

import com.ephemera.core.diagnostics.MixinHealth;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.Arrays;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;

/** Shared by both multi-draw implementations. A refill may leave the ordered draw list unchanged. */
final class RegionalPlanVisibility {
	private static boolean hooksConfirmed;
	private Object atlas;
	private int width, height;
	private long frontier, digest1, digest2;
	private int size;
	private boolean hashed;
	private RenderSection[] sections = new RenderSection[0];
	private long[] nodes = new long[0];

	/** Invalidate on resize, same-size atlas replacement or an expected-chunk membership change. */
	boolean updateTarget(Object atlas, int width, int height, long frontier) {
		if (atlas == this.atlas && width == this.width && height == this.height && frontier == this.frontier) {
			return true;
		}
		this.atlas = atlas;
		this.width = width;
		this.height = height;
		this.frontier = frontier;
		return false;
	}

	boolean updateTarget(Object atlas) {
		var client = Minecraft.getInstance();
		var window = client.getWindow();
		var renderer = client.levelRenderer;
		long epoch = renderer != null && (Object) renderer.sectionOcclusionGraph() instanceof FlatGraphAccess access
			? access.ephemera$expectedChunksEpoch() : -1L;
		return updateTarget(atlas, window.getWidth(), window.getHeight(), epoch);
	}

	// Both the flat graph and vanilla append hook maintain the rolling digest. A foreign
	// replacement may append without updating it. Never cache an incomplete digest.
	private static boolean completeDigest(int count) {
		if (TerrainTopology.visibleSectionsDigestSize != count) return false;
		if (!hooksConfirmed) {
			hooksConfirmed = MixinHealth.isApplied("SectionOcclusionGraphDigestMixin")
				&& MixinHealth.isApplied("TerrainLevelRendererChunkBatchMixin");
		}
		return hooksConfirmed && !MixinHealth.hasFailed("SectionOcclusionGraphDigestMixin")
			&& !MixinHealth.hasFailed("TerrainLevelRendererChunkBatchMixin");
	}

	void capture(Object[] elements, int count) {
		int previous = hashed ? 0 : size;
		hashed = completeDigest(count);
		size = count;
		if (hashed) {
			digest1 = TerrainTopology.visibleSectionsDigest1;
			digest2 = TerrainTopology.visibleSectionsDigest2;
			if (previous > 0) Arrays.fill(sections, 0, previous, null);
			return;
		}
		if (count > sections.length) {
			int capacity = Math.max(count, sections.length + (sections.length >> 1));
			sections = new RenderSection[capacity];
			nodes = new long[capacity];
		}
		for (int i = 0; i < count; i++) {
			RenderSection section = (RenderSection) elements[i];
			sections[i] = section;
			nodes[i] = section.getSectionNode();
		}
		if (count < previous) Arrays.fill(sections, count, previous, null);
	}

	boolean matches(ObjectArrayList<RenderSection> visible) {
		if (visible.size() != size) return false;
		if (hashed) {
			return completeDigest(size) && digest1 == TerrainTopology.visibleSectionsDigest1
				&& digest2 == TerrainTopology.visibleSectionsDigest2;
		}
		Object[] elements = visible.elements();
		for (int i = 0; i < size; i++) {
			if (elements[i] != sections[i] || sections[i].getSectionNode() != nodes[i]) return false;
		}
		return true;
	}

	void clear() {
		atlas = null;
		size = 0;
		hashed = false;
		sections = new RenderSection[0];
		nodes = new long[0];
	}
}
