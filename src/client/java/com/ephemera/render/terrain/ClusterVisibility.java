package com.ephemera.render.terrain;

import com.ephemera.core.terrain.ClusterOrder;
import com.ephemera.core.terrain.FlatVisibilityMath;
import com.ephemera.mixin.client.particle.FrustumAccessor;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.SectionPos;
import org.joml.FrustumIntersection;

import java.util.List;

/** One occupancy word per cluster. A set bit names the corresponding leaf in vanilla traversal order. */
final class ClusterVisibility {
	private ClusterVisibility() {}

	static void append(FlatGraphBuffer graph, Frustum frustum, List<RenderSection> out, List<RenderSection> nearby) {
		ClusterOrder order = graph.order;
		FrustumAccessor cubes = frustum instanceof FrustumAccessor access ? access : null;
		long first = TerrainTopology.visibleSectionsDigest1, second = TerrainTopology.visibleSectionsDigest2;
		int count = 0;
		for (int c = 0; c < order.size(); c++) {
			long mask = graph.occupied[c];
			if (mask == 0) continue;
			int x = order.x[c] << 4, y = order.y[c] << 4, z = order.z[c] << 4;
			int result = frustum == null ? FrustumIntersection.INSIDE : cubes == null ? FrustumIntersection.INTERSECT
				: cubes.ephemera$cube(x, y, z, x + 64, y + 64, z + 64);
			if (result >= 0) continue;
			while (mask != 0) {
				int slot = order.slots[(c << 6) + Long.numberOfTrailingZeros(mask)];
				mask &= mask - 1;
				RenderSection section = graph.section(slot);
				long node = graph.nodes[slot];
				if (section.getSectionNode() != node) continue;
				if (result == FrustumIntersection.INTERSECT && !frustum.isVisible(section.getBoundingBox())) continue;
				out.add(section);
				if (nearby == null) continue; // A mesh-only guard band must not affect the extractor.
				first = first * 0x9E3779B97F4A7C15L + node;
				second = (second ^ Long.rotateLeft(node, 31)) * 0xFF51AFD7ED558CCDL;
				count++;
				if (FlatVisibilityMath.near(SectionPos.x(node), graph.cx)
						&& FlatVisibilityMath.near(SectionPos.y(node), graph.cy)
						&& FlatVisibilityMath.near(SectionPos.z(node), graph.cz)) nearby.add(section);
			}
		}
		if (nearby != null) {
			TerrainTopology.visibleSectionsDigest1 = first;
			TerrainTopology.visibleSectionsDigest2 = second;
			TerrainTopology.visibleSectionsDigestSize += count;
		}
	}
}
