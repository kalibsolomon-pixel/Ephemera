package com.ephemera.core.terrain;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Pure-Java off-thread baker that converts Minecraft's 28-byte {@code DefaultVertexFormat.BLOCK}
 * quads into compact 16-byte {@code uvec4} vertices (64 bytes/quad, zero index buffer) grouped
 * into 32-quad hardware meshlets (128 vertices, 64 triangles — one AMD Wave32 / NVIDIA Warp32)
 * with conservative 8-bit local AABBs for GPU compute frustum culling.
 *
 * <h3>Packed 16-byte Vertex ({@code uvec4})</h3>
 * <ul>
 *   <li>{@code w0}: {@code int16(round(x * 1024)) | (int16(round(y * 1024)) << 16)}</li>
 *   <li>{@code w1}: {@code int16(round(z * 1024)) | ((uv2_x & 0xFF) << 16) | ((uv2_y & 0xFF) << 24)}</li>
 *   <li>{@code w2}: raw RGBA8 UNORM color word</li>
 *   <li>{@code w3}: {@code uint16(round(u * 32768)) | (uint16(round(v * 32768)) << 16)}</li>
 * </ul>
 *
 * <h3>Packed 16-byte Meshlet Descriptor ({@code uvec4})</h3>
 * <ul>
 *   <li>{@code w0}: {@code firstQuad} (section-local here; relocated by GPU arena on upload)</li>
 *   <li>{@code w1}: {@code (sectionSlot << 10) | (bucket << 6) | quadCount} ({@code quadCount} in 1..32, {@code bucket} in 0..6)</li>
 *   <li>{@code w2}: {@code minX_u8 | (minY_u8 << 8) | (minZ_u8 << 16) | (maxX_u8 << 24)}, from the
 *   quantized positions widened by the quantization error</li>
 *   <li>{@code w3}: {@code maxY_u8 | (maxZ_u8 << 8) | (layerIndex << 16)}</li>
 * </ul>
 *
 * <p>Any layer containing out-of-range positions, non-representable UVs, or invalid light coords
 * is rejected cleanly so the caller seamlessly falls back to standard multi-draw indirect for
 * that layer with zero visual discrepancy.
 */
public final class MeshletBaker {
	public static final int BLOCK_STRIDE = 28;
	public static final int VERTICES_PER_QUAD = 4;
	public static final int QUADS_PER_MESHLET = 32;
	public static final int INTS_PER_VERTEX = 4;
	public static final int INTS_PER_QUAD = VERTICES_PER_QUAD * INTS_PER_VERTEX; // 16 ints = 64 bytes
	public static final int INTS_PER_MESHLET = 4; // 4 ints = 16 bytes
	public static final int BYTES_PER_QUAD = INTS_PER_QUAD * 4;
	public static final int BYTES_PER_MESHLET = INTS_PER_MESHLET * 4;

	public static final float POS_SCALE = 1024.0f;
	public static final float INV_POS_SCALE = 1.0f / POS_SCALE;
	public static final float UV_SCALE = 32768.0f;
	public static final float INV_UV_SCALE = 1.0f / UV_SCALE;

	/** Quantized meshlet AABB covers section-local coordinates in [-2.0, +18.0]. */
	public static final float AABB_MIN = -2.0f;
	public static final float AABB_MAX = 18.0f;
	public static final float AABB_RANGE = AABB_MAX - AABB_MIN; // 20.0f
	public static final float AABB_SCALE = 255.0f / AABB_RANGE;

	private static final float MAX_POS_ERROR = 1.0f / 1024.0f;
	private static final float MAX_UV_ERROR = 2.0e-5f;

	private static final VarHandle FLOAT = MethodHandles.byteArrayViewVarHandle(float[].class, ByteOrder.nativeOrder());
	private static final VarHandle INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.nativeOrder());

	// Bounded power-of-2 int[] recycling pool for off-thread baked meshlet payloads (256 B .. 512 KB).
	// Sized at 32 MB / 32 per bucket so chunk-rebuild bursts recycle cleanly without pool misses.
	private static final int POOL_MIN_SHIFT = 6;   // 64 ints = 256 B
	private static final int POOL_MAX_SHIFT = 17;  // 131072 ints = 512 KB
	private static final int POOL_BUCKETS = POOL_MAX_SHIFT - POOL_MIN_SHIFT + 1;
	private static final int POOL_MAX_PER_BUCKET = 32;
	private static final long POOL_MAX_BYTES = 32L * 1024L * 1024L;
	private static final Object POOL_LOCK = new Object();
	private static final int[][][] POOL = new int[POOL_BUCKETS][POOL_MAX_PER_BUCKET][];
	private static final int[] POOL_COUNTS = new int[POOL_BUCKETS];
	private static long poolBytes;

	private static int poolBucket(int len) {
		if (len <= 0) {
			return -1;
		}
		int shift = 32 - Integer.numberOfLeadingZeros(Math.max(1, len - 1));
		if (shift < POOL_MIN_SHIFT) {
			shift = POOL_MIN_SHIFT;
		}
		return shift <= POOL_MAX_SHIFT ? (shift - POOL_MIN_SHIFT) : -1;
	}

	private static int[] borrowInts(int needed) {
		int b = poolBucket(needed);
		if (b < 0) {
			return new int[needed];
		}
		synchronized (POOL_LOCK) {
			int n = POOL_COUNTS[b];
			if (n > 0) {
				int[] arr = POOL[b][--n];
				POOL[b][n] = null;
				POOL_COUNTS[b] = n;
				poolBytes -= (long) arr.length * 4L;
				return arr;
			}
		}
		return new int[1 << (b + POOL_MIN_SHIFT)];
	}

	/** Returns a baked payload's CPU arrays to the bounded pool after GPU upload. */
	public static void recycle(BakedSectionMeshlets baked) {
		if (baked == null) {
			return;
		}
		returnInts(baked.quadWords);
		returnInts(baked.meshletWords);
	}

	private static void returnInts(int[] arr) {
		if (arr == null || arr.length == 0 || (arr.length & (arr.length - 1)) != 0) {
			return;
		}
		int shift = Integer.numberOfTrailingZeros(arr.length);
		if (shift < POOL_MIN_SHIFT || shift > POOL_MAX_SHIFT) {
			return;
		}
		int b = shift - POOL_MIN_SHIFT;
		long bytes = (long) arr.length * 4L;
		synchronized (POOL_LOCK) {
			int n = POOL_COUNTS[b];
			if (n < POOL_MAX_PER_BUCKET && poolBytes + bytes <= POOL_MAX_BYTES) {
				POOL[b][n] = arr;
				POOL_COUNTS[b] = n + 1;
				poolBytes += bytes;
			}
		}
	}

	/** Flushes all pooled meshlet arrays (called on world unload). */
	public static void clearPool() {
		synchronized (POOL_LOCK) {
			for (int b = 0; b < POOL_BUCKETS; b++) {
				int n = POOL_COUNTS[b];
				for (int i = 0; i < n; i++) {
					POOL[b][i] = null;
				}
				POOL_COUNTS[b] = 0;
			}
			poolBytes = 0L;
		}
	}

	private byte[] scratchBytes = new byte[0];
	private int[] scratchQuads = new int[0];
	private int[] scratchMeshlets = new int[0];
	private final float[] mergedPlanes = new float[DirectionalFaceMask.FACING_COUNT];
	private int totalQuads;
	private int solidMeshlets;
	private int cutoutMeshlets;

	/**
	 * Bakes up to two opaque layers (SOLID and/or CUTOUT) of one section into a single
	 * {@link BakedSectionMeshlets} payload with exact-sized arrays.
	 */
	public BakedSectionMeshlets bake(int sectionX, int sectionY, int sectionZ,
									 float subtractDx, float subtractDy, float subtractDz,
									 ByteBuffer solidVerts, int solidVertCount, QuadBuckets solidBuckets,
									 ByteBuffer cutoutVerts, int cutoutVertCount, QuadBuckets cutoutBuckets) {
		return bakeInternal(sectionX, sectionY, sectionZ, subtractDx, subtractDy, subtractDz,
			solidVerts, solidVertCount, solidBuckets, cutoutVerts, cutoutVertCount, cutoutBuckets, false);
	}

	/**
	 * Bakes up to two opaque layers using bounded pooled {@code int[]} backing arrays; callers
	 * must read {@link BakedSectionMeshlets#quadWordCount()} / {@link BakedSectionMeshlets#meshletWordCount()}
	 * and call {@link #recycle(BakedSectionMeshlets)} after GPU upload.
	 */
	public BakedSectionMeshlets bakePooled(int sectionX, int sectionY, int sectionZ,
										   float subtractDx, float subtractDy, float subtractDz,
										   ByteBuffer solidVerts, int solidVertCount, QuadBuckets solidBuckets,
										   ByteBuffer cutoutVerts, int cutoutVertCount, QuadBuckets cutoutBuckets) {
		return bakeInternal(sectionX, sectionY, sectionZ, subtractDx, subtractDy, subtractDz,
			solidVerts, solidVertCount, solidBuckets, cutoutVerts, cutoutVertCount, cutoutBuckets, true);
	}

	private BakedSectionMeshlets bakeInternal(int sectionX, int sectionY, int sectionZ,
											  float subtractDx, float subtractDy, float subtractDz,
											  ByteBuffer solidVerts, int solidVertCount, QuadBuckets solidBuckets,
											  ByteBuffer cutoutVerts, int cutoutVertCount, QuadBuckets cutoutBuckets,
											  boolean pooled) {
		beginSection();
		bakeLayer(solidVerts, solidVertCount, solidBuckets, 0, subtractDx, subtractDy, subtractDz, null);
		bakeLayer(cutoutVerts, cutoutVertCount, cutoutBuckets, 1, subtractDx, subtractDy, subtractDz, null);
		return finishSection(sectionX, sectionY, sectionZ, pooled);
	}

	/** Resets the scratch payload before packing this section's opaque layers. */
	public void beginSection() {
		totalQuads = 0;
		solidMeshlets = 0;
		cutoutMeshlets = 0;
		for (int b = 0; b < DirectionalFaceMask.FACING_COUNT; b++) {
			mergedPlanes[b] = DirectionalFaceMask.isPositive(b) ? Float.POSITIVE_INFINITY : Float.NEGATIVE_INFINITY;
		}
	}

	/**
	 * Packs the layer immediately after its vertex bake. Pass SOLID (0) before CUTOUT (1).
	 * If the vertex baker has no retained bytes, reads the original buffer.
	 */
	public void bakeLayer(ByteBuffer buffer, int vertexCount, QuadBuckets buckets, int layerIndex,
						  float subDx, float subDy, float subDz, SectionVertexBaker vertexBaker) {
		int quadCount = usableQuads(buffer, vertexCount);
		if (quadCount == 0 || vertexCount > buffer.remaining() / BLOCK_STRIDE) {
			return;
		}

		int bytes = vertexCount * BLOCK_STRIDE;
		byte[] raw = vertexBaker == null ? null : vertexBaker.bakedBytes();
		if (raw == null || raw.length < bytes) {
			raw = scratchBytes.length >= bytes ? scratchBytes
				: (scratchBytes = new byte[Math.max(bytes, scratchBytes.length + (scratchBytes.length >> 1))]);
			buffer.get(buffer.position(), raw, 0, bytes);
		}

		int meshletBase = solidMeshlets + cutoutMeshlets;
		scratchQuads = ensureInts(scratchQuads, (totalQuads + quadCount) * INTS_PER_QUAD, totalQuads * INTS_PER_QUAD);
		scratchMeshlets = ensureInts(scratchMeshlets,
			(meshletBase + estimateMaxMeshlets(quadCount, buckets)) * INTS_PER_MESHLET, meshletBase * INTS_PER_MESHLET);
		int packed = packLayer(raw, quadCount, buckets, layerIndex, subDx, subDy, subDz,
			scratchQuads, totalQuads, scratchMeshlets, meshletBase, mergedPlanes);
		commitLayer(quadCount, layerIndex, packed);
	}

	/** Copies the completed section out of scratch storage into pooled arrays. */
	public BakedSectionMeshlets finishPooled(int sectionX, int sectionY, int sectionZ) {
		return finishSection(sectionX, sectionY, sectionZ, true);
	}

	private BakedSectionMeshlets finishSection(int sectionX, int sectionY, int sectionZ, boolean pooled) {
		if (totalQuads == 0) {
			return null;
		}

		int layerMask = (solidMeshlets > 0 ? BakedSectionMeshlets.LAYER_SOLID_BIT : 0)
			| (cutoutMeshlets > 0 ? BakedSectionMeshlets.LAYER_CUTOUT_BIT : 0);
		int qLen = totalQuads * INTS_PER_QUAD;
		int[] finalQuads = pooled ? borrowInts(qLen) : new int[qLen];
		System.arraycopy(scratchQuads, 0, finalQuads, 0, qLen);
		int totalMeshlets = solidMeshlets + cutoutMeshlets;
		int mLen = totalMeshlets * INTS_PER_MESHLET;
		int[] finalMeshlets = pooled ? borrowInts(mLen) : new int[mLen];
		System.arraycopy(scratchMeshlets, 0, finalMeshlets, 0, mLen);

		return new BakedSectionMeshlets(sectionX, sectionY, sectionZ, layerMask,
			totalQuads, finalQuads, solidMeshlets, cutoutMeshlets, finalMeshlets, mergedPlanes.clone());
	}

	private static int packLayer(byte[] raw, int quadCount, QuadBuckets buckets, int layerIndex,
						  float subDx, float subDy, float subDz,
						  int[] qOut, int quadBase, int[] mOut, int meshletBase,
						  float[] mergedPlanes) {
		// Pack all vertices first; abort cleanly if any vertex falls outside exact packed bounds.
		int qWrite = quadBase * INTS_PER_QUAD;
		for (int v = 0, off = 0, nVerts = quadCount * VERTICES_PER_QUAD; v < nVerts; v++, off += BLOCK_STRIDE) {
			int light = (int) INT.get(raw, off + 24);
			if (!packVertex(qOut, qWrite,
				(float) FLOAT.get(raw, off) - subDx, (float) FLOAT.get(raw, off + 4) - subDy,
				(float) FLOAT.get(raw, off + 8) - subDz, (int) INT.get(raw, off + 12),
				(float) FLOAT.get(raw, off + 16), (float) FLOAT.get(raw, off + 20),
				light & 0xFFFF, (light >>> 16) & 0xFFFF)) {
				return 0;
			}
			qWrite += INTS_PER_VERTEX;
		}
		return emitLayerMeshlets(qOut, quadCount, buckets, layerIndex, quadBase, mOut, meshletBase, mergedPlanes);
	}

	/** Quantizes one vertex into {@code qOut}; false if it cannot be represented exactly enough. */
	private static boolean packVertex(int[] qOut, int qWrite, float x, float y, float z, int color,
									  float u, float tv, int lu, int lv) {
		if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)
			|| x < AABB_MIN || x > AABB_MAX || y < AABB_MIN || y > AABB_MAX || z < AABB_MIN || z > AABB_MAX) {
			return false;
		}
		int qx = Math.round(x * POS_SCALE);
		int qy = Math.round(y * POS_SCALE);
		int qz = Math.round(z * POS_SCALE);
		if (qx < -32768 || qx > 32767 || qy < -32768 || qy > 32767 || qz < -32768 || qz > 32767
			|| Math.abs(qx * INV_POS_SCALE - x) > MAX_POS_ERROR
			|| Math.abs(qy * INV_POS_SCALE - y) > MAX_POS_ERROR
			|| Math.abs(qz * INV_POS_SCALE - z) > MAX_POS_ERROR) {
			return false;
		}
		if (!Float.isFinite(u) || !Float.isFinite(tv) || u < 0f || u > 1.9999f || tv < 0f || tv > 1.9999f) {
			return false;
		}
		int qu = Math.round(u * UV_SCALE);
		int qv = Math.round(tv * UV_SCALE);
		if ((qu & ~0xFFFF) != 0 || (qv & ~0xFFFF) != 0
			|| Math.abs(qu * INV_UV_SCALE - u) > MAX_UV_ERROR
			|| Math.abs(qv * INV_UV_SCALE - tv) > MAX_UV_ERROR) {
			return false;
		}
		if ((lu & ~0xFF) != 0 || (lv & ~0xFF) != 0) {
			return false;
		}
		qOut[qWrite] = (qx & 0xFFFF) | ((qy & 0xFFFF) << 16);
		qOut[qWrite + 1] = (qz & 0xFFFF) | (lu << 16) | (lv << 24);
		qOut[qWrite + 2] = color;
		qOut[qWrite + 3] = qu | (qv << 16);
		return true;
	}

	private static int emitLayerMeshlets(int[] qOut, int quadCount, QuadBuckets buckets, int layerIndex,
										 int quadBase, int[] mOut, int meshletBase, float[] mergedPlanes) {
		// Merge conservative directional planes if bucketed; otherwise treat all quads as UNASSIGNED.
		boolean hasBuckets = buckets != null && buckets.quadCount() == quadCount;
		int meshletCount = 0;
		if (hasBuckets) {
			float[] planes = buckets.planesRef();
			for (int b = 0; b < DirectionalFaceMask.FACING_COUNT; b++) {
				if (DirectionalFaceMask.isPositive(b)) {
					mergedPlanes[b] = Math.min(mergedPlanes[b], planes[b]);
				} else {
					mergedPlanes[b] = Math.max(mergedPlanes[b], planes[b]);
				}
			}
			int[] offsets = buckets.offsetsRef();
			for (int s = 0; s < DirectionalFaceMask.BUCKET_COUNT; s++) {
				int start = offsets[s];
				int end = offsets[s + 1];
				if (end <= start) {
					continue;
				}
				int bucket = QuadBuckets.bucketAt(s);
				meshletCount += emitBucketMeshlets(qOut, start, end,
					bucket, layerIndex, quadBase, mOut, meshletBase + meshletCount);
			}
		} else {
			meshletCount = emitBucketMeshlets(qOut, 0, quadCount,
				DirectionalFaceMask.UNASSIGNED, layerIndex, quadBase, mOut, meshletBase);
		}
		return meshletCount;
	}

	/**
	 * Meshlet bounds come from the packed vertices just written, so the raw floats are read once.
	 * The GPU draws the quantized positions; widening by {@link #MAX_POS_ERROR} also keeps every
	 * box at least as large as one computed from the original floats.
	 */
	private static int emitBucketMeshlets(int[] qOut, int startQuad, int endQuad, int bucket, int layerIndex,
										  int quadBase, int[] mOut, int meshletWriteStart) {
		int emitted = 0;
		int mIdx = meshletWriteStart * INTS_PER_MESHLET;
		for (int q = startQuad; q < endQuad; q += QUADS_PER_MESHLET) {
			int count = Math.min(QUADS_PER_MESHLET, endQuad - q);
			int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
			int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
			int w = (quadBase + q) * INTS_PER_QUAD;
			for (int v = 0, nv = count * VERTICES_PER_QUAD; v < nv; v++, w += INTS_PER_VERTEX) {
				int xy = qOut[w];
				int x = (short) xy;
				int y = xy >> 16;
				int z = (short) qOut[w + 1];
				if (x < minX) minX = x;
				if (y < minY) minY = y;
				if (z < minZ) minZ = z;
				if (x > maxX) maxX = x;
				if (y > maxY) maxY = y;
				if (z > maxZ) maxZ = z;
			}
			mOut[mIdx] = quadBase + q;
			mOut[mIdx + 1] = (bucket << 6) | count;
			mOut[mIdx + 2] = aabbFloor(minX) | (aabbFloor(minY) << 8) | (aabbFloor(minZ) << 16) | (aabbCeil(maxX) << 24);
			mOut[mIdx + 3] = aabbCeil(maxY) | (aabbCeil(maxZ) << 8) | (layerIndex << 16);
			mIdx += INTS_PER_MESHLET;
			emitted++;
		}
		return emitted;
	}

	static int aabbFloor(int quantized) {
		return clampByte((int) Math.floor((quantized * INV_POS_SCALE - MAX_POS_ERROR - AABB_MIN) * AABB_SCALE));
	}

	static int aabbCeil(int quantized) {
		return clampByte((int) Math.ceil((quantized * INV_POS_SCALE + MAX_POS_ERROR - AABB_MIN) * AABB_SCALE));
	}

	/**
	 * Streams one opaque layer straight into the section payload, for callers that decode their own
	 * vertex format and would otherwise expand it into {@link #BLOCK_STRIDE}-byte vertices first.
	 * Use between {@link #beginSection()} and {@link #finishPooled}, one layer at a time, SOLID first.
	 */
	public final class LayerWriter {
		private int layerIndex;
		private int quadCount;
		private QuadBuckets buckets;
		private int written;
		private boolean rejected;

		private LayerWriter() {}

		/** Packs the next vertex; once one is rejected, {@link #endLayer()} drops the whole layer. */
		public void putVertex(float x, float y, float z, int color, float u, float v, int lu, int lv) {
			if (rejected) {
				return;
			}
			if (written >= quadCount * VERTICES_PER_QUAD
				|| !packVertex(scratchQuads, (totalQuads * VERTICES_PER_QUAD + written) * INTS_PER_VERTEX,
					x, y, z, color, u, v, lu, lv)) {
				rejected = true;
				return;
			}
			written++;
		}

		/** Emits the layer's meshlets; returns how many, or 0 when the layer was rejected or incomplete. */
		public int endLayer() {
			int packed = 0;
			if (!rejected && written == quadCount * VERTICES_PER_QUAD) {
				int meshletBase = solidMeshlets + cutoutMeshlets;
				scratchMeshlets = ensureInts(scratchMeshlets,
					(meshletBase + estimateMaxMeshlets(quadCount, buckets)) * INTS_PER_MESHLET, meshletBase * INTS_PER_MESHLET);
				packed = emitLayerMeshlets(scratchQuads, quadCount, buckets, layerIndex, totalQuads,
					scratchMeshlets, meshletBase, mergedPlanes);
				commitLayer(quadCount, layerIndex, packed);
			}
			quadCount = 0;
			buckets = null;
			rejected = true;
			return packed;
		}
	}

	private final LayerWriter layerWriter = new LayerWriter();

	/**
	 * Starts streaming a layer of {@code quadCount} quads. The writer expects exactly four
	 * {@link LayerWriter#putVertex} calls per quad, in bucket order when {@code buckets} is given.
	 */
	public LayerWriter beginLayer(int layerIndex, int quadCount, QuadBuckets buckets) {
		LayerWriter w = layerWriter;
		w.layerIndex = layerIndex;
		w.quadCount = Math.max(0, quadCount);
		w.buckets = buckets;
		w.written = 0;
		w.rejected = quadCount <= 0;
		if (quadCount > 0) {
			scratchQuads = ensureInts(scratchQuads, (totalQuads + quadCount) * INTS_PER_QUAD, totalQuads * INTS_PER_QUAD);
		}
		return w;
	}

	private void commitLayer(int quadCount, int layerIndex, int packed) {
		if (packed > 0) {
			totalQuads += quadCount;
			if (layerIndex == 0) {
				solidMeshlets = packed;
			} else {
				cutoutMeshlets = packed;
			}
		}
	}

	private static int usableQuads(ByteBuffer verts, int vertexCount) {
		if (verts == null || vertexCount <= 0 || vertexCount % VERTICES_PER_QUAD != 0) {
			return 0;
		}
		return vertexCount / VERTICES_PER_QUAD;
	}

	private static int estimateMaxMeshlets(int quads, QuadBuckets buckets) {
		if (quads <= 0) {
			return 0;
		}
		// At most 7 partial buckets + ceil(quads / 32)
		return (quads + QUADS_PER_MESHLET - 1) / QUADS_PER_MESHLET + (buckets != null ? DirectionalFaceMask.BUCKET_COUNT : 1);
	}

	private static int clampByte(int v) {
		return v < 0 ? 0 : Math.min(255, v);
	}

	private static int[] ensureInts(int[] arr, int needed, int used) {
		if (arr.length >= needed) {
			return arr;
		}
		int[] grown = new int[Math.max(needed, arr.length + (arr.length >> 1))];
		System.arraycopy(arr, 0, grown, 0, used);
		return grown;
	}
}
