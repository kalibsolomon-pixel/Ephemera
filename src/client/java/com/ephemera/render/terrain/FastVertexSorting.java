package com.ephemera.render.terrain;

import com.ephemera.core.terrain.TranslucentBucketSorter;
import com.mojang.blaze3d.vertex.CompactVectorArray;
import com.mojang.blaze3d.vertex.VertexSorting;
import java.nio.ByteBuffer;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryUtil;

/**
 * Drop-in replacement for {@code VertexSorting.byDistance(x, y, z)} used for translucent
 * section geometry. Distances are computed with the same primitive JOML overload vanilla's
 * {@code origin.distanceSquared(centroid)} reduces to, and the stable radix sort yields exactly
 * the order of vanilla's stable descending merge sort, without its boxed comparator and
 * O(n log n) comparisons. Scratch buffers are per thread; only the returned order array is
 * allocated, as the {@link VertexSorting} contract requires a fresh array.
 *
 * <p>Callers that consume the order immediately (the staged-buffer upload) can skip the
 * {@link CompactVectorArray} and the returned array entirely: decode centroids into
 * {@link #centroidScratch}, order them with {@link #sortToScratch} and emit indices with
 * {@link #writeQuadIndices}, producing the same bytes as {@code MeshData.SortState}.
 */
public final class FastVertexSorting implements VertexSorting {
	private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);
	private static final ThreadLocal<FastVertexSorting> REUSABLE = ThreadLocal.withInitial(() -> new FastVertexSorting(0.0f, 0.0f, 0.0f));

	/**
	 * Returns this thread's reusable sorting instance re-aimed at the given origin. Safe because
	 * {@link #sort} runs synchronously on the calling thread (chunk-builder worker or render
	 * thread), uses only thread-local scratch, and the instance never escapes the sort call.
	 */
	public static FastVertexSorting forCurrentThread(float x, float y, float z) {
		FastVertexSorting sorter = REUSABLE.get();
		sorter.originX = x;
		sorter.originY = y;
		sorter.originZ = z;
		return sorter;
	}

	private float originX;
	private float originY;
	private float originZ;

	/** Direct construction for call sites whose sorter lifetime is not provably synchronous. */
	public FastVertexSorting(float x, float y, float z) {
		this.originX = x;
		this.originY = y;
		this.originZ = z;
	}

	@Override
	public int[] sort(CompactVectorArray centroids) {
		int n = centroids.size();
		int[] out = new int[n];
		if (n == 0) {
			return out;
		}
		Scratch s = SCRATCH.get();
		float[] keys = s.keys(n);
		Vector3f v = s.centroid;
		float ox = originX;
		float oy = originY;
		float oz = originZ;
		for (int i = 0; i < n; i++) {
			centroids.get(i, v);
			float dx = v.x - ox;
			float dy = v.y - oy;
			float dz = v.z - oz;
			// org.joml.Math.fma follows the same USE_MATH_FMA option as JOML's
			// Vector3fc.distanceSquared (non-FMA a*b+c by default), so key values — and hence
			// tie-breaking order — are bit-identical to vanilla's sort.
			keys[i] = org.joml.Math.fma(dx, dx, org.joml.Math.fma(dy, dy, dz * dz));
		}
		s.sorter.sortDescending(keys, n, out);
		return out;
	}

	/**
	 * Same order as {@link #sort} for the {@code quadCount} centroids packed as x, y, z triples in
	 * {@code coords}, written into this thread's reusable order array. The returned array may be
	 * longer than {@code quadCount} and is only valid until this thread's next call.
	 */
	public int[] sortToScratch(float[] coords, int quadCount) {
		if (quadCount < 0 || coords.length / 3 < quadCount) {
			throw new IllegalArgumentException("coords too small");
		}
		Scratch s = SCRATCH.get();
		int[] out = s.order(quadCount);
		if (quadCount == 0) {
			return out;
		}
		float[] keys = s.keys(quadCount);
		float ox = originX;
		float oy = originY;
		float oz = originZ;
		for (int i = 0, c = 0; i < quadCount; i++, c += 3) {
			float dx = coords[c] - ox;
			float dy = coords[c + 1] - oy;
			float dz = coords[c + 2] - oz;
			keys[i] = org.joml.Math.fma(dx, dx, org.joml.Math.fma(dy, dy, dz * dz));
		}
		s.sorter.sortDescending(keys, quadCount, out);
		return out;
	}

	/**
	 * Returns this thread's reusable centroid array, at least {@code 3 * quadCount} long. Its
	 * contents are unspecified; callers overwrite every triple they sort.
	 */
	public static float[] centroidScratch(int quadCount) {
		return SCRATCH.get().coords(quadCount);
	}

	/**
	 * Bit-exact equivalent of {@code MeshData.decodeQuadCentroids} for one vertex slice starting
	 * at native {@code address} (the view {@code ByteBufferBuilder.Result.byteBuffer()} would
	 * create: native byte order, position 0): writes the midpoint of each quad's first and third
	 * vertex positions into {@code coords} from quad {@code firstQuad} onward. The caller
	 * guarantees the slice holds {@code vertexCount * vertexSize} readable bytes and that the
	 * position's three floats fit inside one vertex.
	 */
	public static void decodeQuadCentroids(long address, int vertexCount, int vertexSize, int positionOffset, float[] coords, int firstQuad) {
		int quadStride = vertexSize * 4;
		int quads = vertexCount / 4;
		long quadAddress = address + positionOffset;
		int c = firstQuad * 3;
		for (int i = 0; i < quads; i++, quadAddress += quadStride, c += 3) {
			long first = quadAddress;
			long third = quadAddress + vertexSize * 2L;
			float x0 = MemoryUtil.memGetFloat(first);
			float y0 = MemoryUtil.memGetFloat(first + 4);
			float z0 = MemoryUtil.memGetFloat(first + 8);
			float x2 = MemoryUtil.memGetFloat(third);
			float y2 = MemoryUtil.memGetFloat(third + 4);
			float z2 = MemoryUtil.memGetFloat(third + 8);
			coords[c] = (x0 + x2) / 2.0f;
			coords[c + 1] = (y0 + y2) / 2.0f;
			coords[c + 2] = (z0 + z2) / 2.0f;
		}
	}

	/**
	 * Writes six indices per quad ({@code 4q, 4q+1, 4q+2, 4q+2, 4q+3, 4q}) in {@code order} with
	 * relative puts, exactly like {@code MeshData.SortState.writeSortedIndexBuffer}: {@code short}
	 * truncation for 16-bit indices, {@code putInt} for 32-bit, in {@code dst}'s byte order.
	 */
	public static void writeQuadIndices(ByteBuffer dst, int[] order, int quadCount, boolean intIndices) {
		if (intIndices) {
			for (int i = 0; i < quadCount; i++) {
				int v = order[i] * 4;
				dst.putInt(v);
				dst.putInt(v + 1);
				dst.putInt(v + 2);
				dst.putInt(v + 2);
				dst.putInt(v + 3);
				dst.putInt(v);
			}
		} else {
			for (int i = 0; i < quadCount; i++) {
				int v = order[i] * 4;
				dst.putShort((short) v);
				dst.putShort((short) (v + 1));
				dst.putShort((short) (v + 2));
				dst.putShort((short) (v + 2));
				dst.putShort((short) (v + 3));
				dst.putShort((short) v);
			}
		}
	}

	private static final class Scratch {
		final TranslucentBucketSorter sorter = new TranslucentBucketSorter();
		final Vector3f centroid = new Vector3f();
		float[] keys = new float[0];
		int[] order = new int[0];
		float[] coords = new float[0];

		float[] keys(int n) {
			if (keys.length < n) {
				keys = new float[Math.max(n, keys.length + (keys.length >> 1))];
			}
			return keys;
		}

		int[] order(int n) {
			if (order.length < n) {
				order = new int[Math.max(n, order.length + (order.length >> 1))];
			}
			return order;
		}

		float[] coords(int quadCount) {
			int n = Math.multiplyExact(quadCount, 3);
			if (coords.length < n) {
				coords = new float[Math.max(n, coords.length + (coords.length >> 1))];
			}
			return coords;
		}
	}
}
