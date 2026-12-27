package com.ephemera.render.instancing;

import com.ephemera.core.render.InstanceRecordLayout;
import com.ephemera.render.fastwrite.CachedItemQuadList;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.IdentityHashMap;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import org.joml.Vector3fc;
import org.jspecify.annotations.Nullable;

/**
 * Baked static item geometry keyed on immutable {@link CachedItemQuadList} identity, with its own
 * capacity cap ({@link #MAX_ITEMS}) independent of {@link ModelGeometryCache#MAX_MODELS}, sharing
 * the same GPU vertex arena and resource-reload/world-unload invalidation lifecycle.
 *
 * <p>Only single-material, non-translucent, non-slanted, non-emissive baked items with valid
 * cardinal face normals are baked; all other items stay on the CPU {@code FastQuadWriter} path.
 * Render thread only.
 */
public final class ItemGeometryCache {
	static final int MAX_ITEMS = 512;
	private static final int MAX_UNBAKEABLE = 1024;
	private static final IdentityHashMap<CachedItemQuadList, ModelGeometry> ITEMS = new IdentityHashMap<>();
	private static final IdentityHashMap<CachedItemQuadList, Boolean> UNBAKEABLE = new IdentityHashMap<>();

	static {
		ModelGeometryCache.registerClearHook(ItemGeometryCache::clear);
	}

	private ItemGeometryCache() {}

	/** Returns the baked 1-part geometry for {@code cached}, or {@code null} if ineligible or full. */
	public static @Nullable ModelGeometry geometry(CachedItemQuadList cached) {
		ModelGeometry existing = ITEMS.get(cached);
		if (existing != null) {
			return existing;
		}
		if (UNBAKEABLE.containsKey(cached) || ITEMS.size() >= MAX_ITEMS) {
			return null;
		}
		ModelGeometry baked = bake(cached);
		if (baked != null) {
			ITEMS.put(cached, baked);
		} else if (UNBAKEABLE.size() < MAX_UNBAKEABLE) {
			UNBAKEABLE.put(cached, Boolean.TRUE);
		}
		return baked;
	}

	private static @Nullable ModelGeometry bake(CachedItemQuadList cached) {
		if (!cached.allPositionsNonNull || cached.hasTranslucency || cached.hasEmissions()) {
			return null;
		}
		BakedQuad[] quads = cached.array;
		int quadCount = quads.length;
		if (quadCount <= 0) {
			return null;
		}
		CachedItemQuadList.MaterialRuns runs = cached.itemRuns();
		if (runs.count != 1 || runs.starts[0] != 0 || runs.ends[0] != quadCount) {
			return null;
		}
		// Reject slanted normals (non-axis face normals cannot be represented by cardinal normalCode).
		for (int i = 0; i < quadCount; i++) {
			BakedQuad q = quads[i];
			Direction dir = q.direction();
			if (dir == null || !matchesCardinalNormal(q, dir)) {
				return null;
			}
		}
		ByteBuffer data = ByteBuffer.allocate(quadCount * 4 * ModelGeometry.VERTEX_BYTES).order(ByteOrder.LITTLE_ENDIAN);
		for (int i = 0; i < quadCount; i++) {
			BakedQuad q = quads[i];
			Direction dir = q.direction();
			int code = InstanceRecordLayout.normalCode(dir.getStepX(), dir.getStepY(), dir.getStepZ());
			if (code < 0) {
				return null;
			}
			putVertex(data, q.position0(), q.packedUV0(), code);
			putVertex(data, q.position1(), q.packedUV1(), code);
			putVertex(data, q.position2(), q.packedUV2(), code);
			putVertex(data, q.position3(), q.packedUV3(), code);
		}
		data.flip();
		int baseVertex = ModelGeometryCache.appendExternal(data, quadCount * 4);
		if (baseVertex < 0) {
			return null;
		}
		return ModelGeometry.forItem(quadCount, baseVertex);
	}

	private static boolean matchesCardinalNormal(BakedQuad q, Direction dir) {
		Vector3fc p0 = q.position0(), p1 = q.position1(), p2 = q.position2();
		float e1x = p1.x() - p0.x(), e1y = p1.y() - p0.y(), e1z = p1.z() - p0.z();
		float e2x = p2.x() - p0.x(), e2y = p2.y() - p0.y(), e2z = p2.z() - p0.z();
		float nx = e1y * e2z - e1z * e2y;
		float ny = e1z * e2x - e1x * e2z;
		float nz = e1x * e2y - e1y * e2x;
		float lenSq = nx * nx + ny * ny + nz * nz;
		if (lenSq < 1e-12f) {
			// Degenerate/collinear triangle in quad: vanilla uses dir's normal anyway.
			return true;
		}
		float dot = nx * dir.getStepX() + ny * dir.getStepY() + nz * dir.getStepZ();
		// Cardinal quads lie strictly perpendicular to their Direction (|dot|^2 ~= lenSq).
		return dot * dot >= 0.9999f * lenSq;
	}

	private static void putVertex(ByteBuffer data, Vector3fc pos, long packedUv, int normalCode) {
		data.putFloat(pos.x()).putFloat(pos.y()).putFloat(pos.z());
		data.putFloat(UVPair.unpackU(packedUv)).putFloat(UVPair.unpackV(packedUv));
		data.putShort((short) 0).putShort((short) normalCode);
	}

	static void clear() {
		ITEMS.clear();
		UNBAKEABLE.clear();
	}
}
