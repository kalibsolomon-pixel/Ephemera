package com.ephemera.render.fastwrite;

import com.ephemera.core.render.VertexPacking;
import com.ephemera.render.fastwrite.FastVertexBuffer.SheetedDecal;
import com.ephemera.render.fastwrite.FastVertexBuffer.SpriteExpander;
import com.ephemera.render.fastwrite.FastVertexTransforms.PoseAccess;
import com.ephemera.render.terrain.VisibleSpriteTracker;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.util.LightCoordsUtil;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.lwjgl.system.MemoryUtil;

import java.util.List;

import static org.joml.Math.fma;
import static org.joml.Math.invsqrt;

public final class FastQuadWriter {
	private static final float[] DECAL_UX = new float[6];
	private static final float[] DECAL_UY = new float[6];
	private static final float[] DECAL_UZ = new float[6];
	private static final float[] DECAL_VX = new float[6];
	private static final float[] DECAL_VY = new float[6];
	private static final float[] DECAL_VZ = new float[6];

	static {
		// Precompute exact orthogonal projection rows for SheetedDecalTextureGenerator.setNormal.
		Vector3f bx = new Vector3f();
		Vector3f by = new Vector3f();
		Vector3f bz = new Vector3f();
		for (Direction dir : Direction.values()) {
			int o = dir.ordinal();
			var rot = dir.getRotation();
			bx.set(1, 0, 0).rotateY((float) Math.PI).rotateX((float) (-Math.PI / 2)).rotate(rot);
			by.set(0, 1, 0).rotateY((float) Math.PI).rotateX((float) (-Math.PI / 2)).rotate(rot);
			bz.set(0, 0, 1).rotateY((float) Math.PI).rotateX((float) (-Math.PI / 2)).rotate(rot);
			DECAL_UX[o] = -bx.x;
			DECAL_UY[o] = -by.x;
			DECAL_UZ[o] = -bz.x;
			DECAL_VX[o] = -bx.y;
			DECAL_VY[o] = -by.y;
			DECAL_VZ[o] = -bz.y;
		}
	}

	private FastQuadWriter() {}

	private static final Direction[] DIRECTIONS = Direction.values();

	// Per-run direction caches for writeSheetedDecalRun / writeItemRun (never escape the method).
	// Reachable from chunk-builder worker threads (item-frame glint bakes during section compile)
	// as well as the render thread, so mirror the FastCuboidWriter dual pattern: render-thread static + ThreadLocal.
	private static final class DecalScratch {
		final int[] cachedNormal = new int[6];
		final int[] cachedDecalOrd = new int[6];
		final int[] itemNormal = new int[6];
	}

	private static final DecalScratch RENDER_DECAL_SCRATCH = new DecalScratch();
	private static final ThreadLocal<DecalScratch> DECAL_SCRATCH = ThreadLocal.withInitial(DecalScratch::new);
	private static volatile Thread decalRenderThread;

	// Render-thread 4-slot exact bit-identical vertex cache for CachedItemQuadList uniform runs
	// (held items + foil glint). Also provides stable off-heap transformed (tx, ty, tz) coordinates
	// so a foil run immediately following a moving base run copies positions without matrix math.
	private static final int ITEM_CACHE_SLOTS = 4;
	private static final int ITEM_CACHE_MAX_QUADS = 512;
	private static final ItemRunCacheEntry[] ITEM_RUN_CACHE = new ItemRunCacheEntry[ITEM_CACHE_SLOTS];
	private static ItemRunCacheEntry lastBaseRunEntry;

	// Group-local base->foil transformed XYZ scratch for ItemFeatureRenderer.buildGroup():
	// buildGroup() processes ALL base submits in loop 1 and ALL foil submits in loop 2, so a
	// 4-slot cache thrashes on crowds. Recording compact 12-byte/vertex (tx,ty,tz) only for
	// STANDARD-foiled base runs lets loop 2 reuse exact transformed positions in O(1) cursor order.
	private static final int GROUP_MAX_RUNS = 512;
	private static final int GROUP_XYZ_MAX_BYTES = 1_048_576; // 1 MiB (~21,845 quads)
	private static final CachedItemQuadList[] GROUP_CACHED = new CachedItemQuadList[GROUP_MAX_RUNS];
	private static final int[] GROUP_START = new int[GROUP_MAX_RUNS];
	private static final int[] GROUP_END = new int[GROUP_MAX_RUNS];
	private static final int[] GROUP_BYTE_OFF = new int[GROUP_MAX_RUNS];
	private static final int[] GROUP_POSE_BITS = new int[GROUP_MAX_RUNS * 12];
	private static long groupXyzAddr;
	private static int groupXyzCapBytes;
	private static int groupXyzUsedBytes;
	private static final int GROUP_CACHE_PROBE_PERIOD = 61;
	private static int groupRunCount;
	private static int groupFoilCursor;
	private static boolean inItemGroup;
	private static int groupMissStreak;
	private static int groupMissSkips;

	static {
		for (int i = 0; i < ITEM_CACHE_SLOTS; i++) {
			ITEM_RUN_CACHE[i] = new ItemRunCacheEntry();
		}
	}

	private static final class ItemRunCacheEntry {
		CachedItemQuadList cached;
		int start;
		int end;
		int layoutId; // 0 = ENTITY, 1 = POSITION_TEX
		int stride;
		int packedColor;
		int packedOverlay;
		int packedLight;
		boolean trusted;
		int p00, p01, p02, p10, p11, p12, p20, p21, p22, p30, p31, p32;
		int n00, n01, n02, n10, n11, n12, n20, n21, n22;
		long addr;
		int capacity;
		int byteLen;

		boolean matchesPose(Matrix4f m) {
			return Float.floatToRawIntBits(m.m00()) == p00 && Float.floatToRawIntBits(m.m01()) == p01 && Float.floatToRawIntBits(m.m02()) == p02
				&& Float.floatToRawIntBits(m.m10()) == p10 && Float.floatToRawIntBits(m.m11()) == p11 && Float.floatToRawIntBits(m.m12()) == p12
				&& Float.floatToRawIntBits(m.m20()) == p20 && Float.floatToRawIntBits(m.m21()) == p21 && Float.floatToRawIntBits(m.m22()) == p22
				&& Float.floatToRawIntBits(m.m30()) == p30 && Float.floatToRawIntBits(m.m31()) == p31 && Float.floatToRawIntBits(m.m32()) == p32;
		}

		boolean matchesNormal(Matrix3f n) {
			return Float.floatToRawIntBits(n.m00()) == n00 && Float.floatToRawIntBits(n.m01()) == n01 && Float.floatToRawIntBits(n.m02()) == n02
				&& Float.floatToRawIntBits(n.m10()) == n10 && Float.floatToRawIntBits(n.m11()) == n11 && Float.floatToRawIntBits(n.m12()) == n12
				&& Float.floatToRawIntBits(n.m20()) == n20 && Float.floatToRawIntBits(n.m21()) == n21 && Float.floatToRawIntBits(n.m22()) == n22;
		}

		boolean matchesEntity(CachedItemQuadList c, int s, int e, int st, int col, int ov, int li, boolean tr, Matrix4f m, Matrix3f n) {
			return addr != 0L && cached == c && start == s && end == e && layoutId == 0 && stride == st
				&& packedColor == col && packedOverlay == ov && packedLight == li && trusted == tr
				&& matchesPose(m) && matchesNormal(n);
		}

		boolean matchesPosTex(CachedItemQuadList c, int s, int e, int st, Matrix4f m) {
			return addr != 0L && cached == c && start == s && end == e && layoutId == 1 && stride == st
				&& matchesPose(m);
		}

		void storePose(Matrix4f m) {
			p00 = Float.floatToRawIntBits(m.m00()); p01 = Float.floatToRawIntBits(m.m01()); p02 = Float.floatToRawIntBits(m.m02());
			p10 = Float.floatToRawIntBits(m.m10()); p11 = Float.floatToRawIntBits(m.m11()); p12 = Float.floatToRawIntBits(m.m12());
			p20 = Float.floatToRawIntBits(m.m20()); p21 = Float.floatToRawIntBits(m.m21()); p22 = Float.floatToRawIntBits(m.m22());
			p30 = Float.floatToRawIntBits(m.m30()); p31 = Float.floatToRawIntBits(m.m31()); p32 = Float.floatToRawIntBits(m.m32());
		}

		void storeNormal(Matrix3f n) {
			n00 = Float.floatToRawIntBits(n.m00()); n01 = Float.floatToRawIntBits(n.m01()); n02 = Float.floatToRawIntBits(n.m02());
			n10 = Float.floatToRawIntBits(n.m10()); n11 = Float.floatToRawIntBits(n.m11()); n12 = Float.floatToRawIntBits(n.m12());
			n20 = Float.floatToRawIntBits(n.m20()); n21 = Float.floatToRawIntBits(n.m21()); n22 = Float.floatToRawIntBits(n.m22());
		}

		boolean ensureCapacity(int bytes) {
			if (capacity >= bytes && addr != 0L) {
				return true;
			}
			int alloc = Math.max(bytes, 4096);
			long newAddr = addr != 0L ? MemoryUtil.nmemRealloc(addr, alloc) : MemoryUtil.nmemAlloc(alloc);
			if (newAddr == 0L) {
				return false;
			}
			addr = newAddr;
			capacity = alloc;
			return true;
		}
	}

	private static boolean isRenderThreadFast() {
		Thread cur = Thread.currentThread();
		if (cur == decalRenderThread) {
			return true;
		}
		if (decalRenderThread == null && com.mojang.blaze3d.systems.RenderSystem.isOnRenderThread()) {
			decalRenderThread = cur;
			return true;
		}
		return false;
	}

	private static int itemCacheSlot(CachedItemQuadList cached, int start, int layoutId) {
		int h = System.identityHashCode(cached) ^ (start * 31) ^ (layoutId * 2);
		return h & (ITEM_CACHE_SLOTS - 1);
	}

	/** Begins a render-thread {@code ItemFeatureRenderer.buildGroup} pass for group-local base->foil XYZ reuse. */
	public static void beginItemGroup() {
		if (!isRenderThreadFast()) {
			return;
		}
		for (int i = 0; i < groupRunCount; i++) {
			GROUP_CACHED[i] = null;
		}
		inItemGroup = true;
		groupRunCount = 0;
		groupFoilCursor = 0;
		groupXyzUsedBytes = 0;
	}

	/** Ends a render-thread {@code ItemFeatureRenderer.buildGroup} pass and drops all model references. */
	public static void endItemGroup() {
		if (!inItemGroup) {
			return;
		}
		for (int i = 0; i < groupRunCount; i++) {
			GROUP_CACHED[i] = null;
		}
		groupRunCount = 0;
		groupFoilCursor = 0;
		groupXyzUsedBytes = 0;
		inItemGroup = false;
	}

	private static long reserveGroupXyz(CachedItemQuadList cached, int start, int end, Matrix4f m) {
		int idx = groupRunCount;
		if (idx >= GROUP_MAX_RUNS) {
			return 0L;
		}
		int bytes = (end - start) * 48; // 4 vertices * 3 floats * 4 bytes
		int off = groupXyzUsedBytes;
		int needed = off + bytes;
		if (bytes <= 0 || needed > GROUP_XYZ_MAX_BYTES) {
			return 0L;
		}
		if (needed > groupXyzCapBytes || groupXyzAddr == 0L) {
			int nextCap = Math.min(GROUP_XYZ_MAX_BYTES, Math.max(needed, Math.max(16384, groupXyzCapBytes << 1)));
			long nextAddr = groupXyzAddr != 0L ? MemoryUtil.nmemRealloc(groupXyzAddr, nextCap) : MemoryUtil.nmemAlloc(nextCap);
			if (nextAddr == 0L) {
				return 0L;
			}
			groupXyzAddr = nextAddr;
			groupXyzCapBytes = nextCap;
		}
		GROUP_CACHED[idx] = cached;
		GROUP_START[idx] = start;
		GROUP_END[idx] = end;
		GROUP_BYTE_OFF[idx] = off;
		int pb = idx * 12;
		GROUP_POSE_BITS[pb] = Float.floatToRawIntBits(m.m00());
		GROUP_POSE_BITS[pb + 1] = Float.floatToRawIntBits(m.m01());
		GROUP_POSE_BITS[pb + 2] = Float.floatToRawIntBits(m.m02());
		GROUP_POSE_BITS[pb + 3] = Float.floatToRawIntBits(m.m10());
		GROUP_POSE_BITS[pb + 4] = Float.floatToRawIntBits(m.m11());
		GROUP_POSE_BITS[pb + 5] = Float.floatToRawIntBits(m.m12());
		GROUP_POSE_BITS[pb + 6] = Float.floatToRawIntBits(m.m20());
		GROUP_POSE_BITS[pb + 7] = Float.floatToRawIntBits(m.m21());
		GROUP_POSE_BITS[pb + 8] = Float.floatToRawIntBits(m.m22());
		GROUP_POSE_BITS[pb + 9] = Float.floatToRawIntBits(m.m30());
		GROUP_POSE_BITS[pb + 10] = Float.floatToRawIntBits(m.m31());
		GROUP_POSE_BITS[pb + 11] = Float.floatToRawIntBits(m.m32());
		groupRunCount = idx + 1;
		groupXyzUsedBytes = needed;
		return groupXyzAddr + off;
	}

	private static boolean groupEntryMatches(int idx, CachedItemQuadList cached, int start, int end, Matrix4f m) {
		if (GROUP_CACHED[idx] != cached || GROUP_START[idx] != start || GROUP_END[idx] != end) {
			return false;
		}
		int pb = idx * 12;
		return GROUP_POSE_BITS[pb] == Float.floatToRawIntBits(m.m00())
			&& GROUP_POSE_BITS[pb + 1] == Float.floatToRawIntBits(m.m01())
			&& GROUP_POSE_BITS[pb + 2] == Float.floatToRawIntBits(m.m02())
			&& GROUP_POSE_BITS[pb + 3] == Float.floatToRawIntBits(m.m10())
			&& GROUP_POSE_BITS[pb + 4] == Float.floatToRawIntBits(m.m11())
			&& GROUP_POSE_BITS[pb + 5] == Float.floatToRawIntBits(m.m12())
			&& GROUP_POSE_BITS[pb + 6] == Float.floatToRawIntBits(m.m20())
			&& GROUP_POSE_BITS[pb + 7] == Float.floatToRawIntBits(m.m21())
			&& GROUP_POSE_BITS[pb + 8] == Float.floatToRawIntBits(m.m22())
			&& GROUP_POSE_BITS[pb + 9] == Float.floatToRawIntBits(m.m30())
			&& GROUP_POSE_BITS[pb + 10] == Float.floatToRawIntBits(m.m31())
			&& GROUP_POSE_BITS[pb + 11] == Float.floatToRawIntBits(m.m32());
	}

	private static long findGroupXyz(CachedItemQuadList cached, int start, int end, Matrix4f m) {
		int n = groupRunCount;
		if (n == 0 || groupXyzAddr == 0L) {
			return 0L;
		}
		int cur = groupFoilCursor;
		if (cur < n && groupEntryMatches(cur, cached, start, end, m)) {
			groupFoilCursor = cur + 1;
			return groupXyzAddr + GROUP_BYTE_OFF[cur];
		}
		for (int i = cur + 1; i < n; i++) {
			if (groupEntryMatches(i, cached, start, end, m)) {
				groupFoilCursor = i + 1;
				return groupXyzAddr + GROUP_BYTE_OFF[i];
			}
		}
		for (int i = 0; i < cur && i < n; i++) {
			if (groupEntryMatches(i, cached, start, end, m)) {
				return groupXyzAddr + GROUP_BYTE_OFF[i];
			}
		}
		return 0L;
	}

	/** Clears cached held-item vertex slices on world/resource unload (render thread). */
	public static void clearItemRunCache() {
		endItemGroup();
		groupMissStreak = 0;
		groupMissSkips = 0;
		lastBaseRunEntry = null;
		if (groupXyzAddr != 0L) {
			MemoryUtil.nmemFree(groupXyzAddr);
			groupXyzAddr = 0L;
			groupXyzCapBytes = 0;
		}
		for (int i = 0; i < ITEM_CACHE_SLOTS; i++) {
			ItemRunCacheEntry e = ITEM_RUN_CACHE[i];
			e.cached = null;
			if (e.addr != 0L) {
				MemoryUtil.nmemFree(e.addr);
				e.addr = 0L;
				e.capacity = 0;
			}
		}
	}

	private static DecalScratch decalScratch() {
		Thread cur = Thread.currentThread();
		if (cur == decalRenderThread) {
			return RENDER_DECAL_SCRATCH;
		}
		if (decalRenderThread == null && com.mojang.blaze3d.systems.RenderSystem.isOnRenderThread()) {
			decalRenderThread = cur;
			return RENDER_DECAL_SCRATCH;
		}
		return DECAL_SCRATCH.get();
	}

	public static boolean write(VertexConsumer consumer, PoseStack.Pose pose, BakedQuad quad, QuadInstance instance) {
		return pose != null && write(consumer, pose, 0, 0, 0, quad, instance);
	}

	public static boolean writeBlock(VertexConsumer consumer, float x, float y, float z, BakedQuad quad, QuadInstance instance) {
		return write(consumer, null, x, y, z, quad, instance);
	}

	/**
	 * Batched fast path for {@code ItemFeatureRenderer.prepareMainSubmit} over a contiguous run of
	 * quads sharing one {@code RenderType} and {@code PoseStack.Pose}: 1 buffer reservation,
	 * 1 pose-matrix load, lazily cached 6-direction normals, and zero per-quad {@code QuadInstance}
	 * switches.
	 */
	public static boolean writeItemRun(VertexConsumer consumer, PoseStack.Pose pose, List<BakedQuad> quads,
			int start, int end, int[] tintLayers, int lightCoords, int overlayCoords, boolean trackSprites) {
		return writeItemRun(consumer, pose, quads, start, end, -1, tintLayers, lightCoords, overlayCoords, trackSprites);
	}

	/** Overload for {@link CachedItemQuadList} callers that already stamped sprites and know the per-run direction mask. */
	public static boolean writeItemRun(VertexConsumer consumer, PoseStack.Pose pose, CachedItemQuadList cached,
			int start, int end, int runDirMask, int[] tintLayers, int lightCoords, int overlayCoords) {
		return writeItemRun(consumer, pose, cached, start, end, runDirMask, tintLayers, lightCoords, overlayCoords, false, false);
	}

	/** Overload also recording group-local transformed XYZ when a matching STANDARD foil run follows in the same group. */
	public static boolean writeItemRun(VertexConsumer consumer, PoseStack.Pose pose, CachedItemQuadList cached,
			int start, int end, int runDirMask, int[] tintLayers, int lightCoords, int overlayCoords, boolean recordForFoil) {
		return writeItemRun(consumer, pose, cached, start, end, runDirMask, tintLayers, lightCoords, overlayCoords, false, recordForFoil);
	}

	private static boolean writeItemRun(VertexConsumer consumer, PoseStack.Pose pose, List<BakedQuad> quads,
			int start, int end, int runDirMask, int[] tintLayers, int lightCoords, int overlayCoords, boolean trackSprites) {
		return writeItemRun(consumer, pose, quads, start, end, runDirMask, tintLayers, lightCoords, overlayCoords, trackSprites, false);
	}

	private static boolean writeItemRun(VertexConsumer consumer, PoseStack.Pose pose, List<BakedQuad> quads,
			int start, int end, int runDirMask, int[] tintLayers, int lightCoords, int overlayCoords, boolean trackSprites,
			boolean recordForFoil) {
		int count = end - start;
		if (count <= 0 || pose == null || !((Object) pose instanceof PoseAccess access)) {
			return false;
		}
		FastBufferState builder = FastVertexBuffer.access(consumer);
		FastVertexLayout layout = FastVertexBuffer.layout(builder);
		if (layout != FastVertexLayout.ENTITY) {
			return false;
		}
		CachedItemQuadList cached = quads instanceof CachedItemQuadList c ? c : null;
		if (cached == null || !cached.allPositionsNonNull) {
			if (!allPositionsValid(quads, cached != null ? cached.array : null, start, end)) {
				return false;
			}
		}
		long address = FastVertexBuffer.reserve(builder, layout, count * 4);
		if (address == 0L) {
			return false;
		}
		int stride = layout.stride;
		int packedOverlay = FastVertexBuffer.packUv(overlayCoords);
		int packedBaseLight = FastVertexBuffer.packUv(lightCoords);
		long overlayLow = packedOverlay & 0xFFFFFFFFL;
		long baseOverlayAndLight = overlayLow | ((long) packedBaseLight << 32);
		long endAddr;
		if (cached != null && cached.allPositionsNonNull) {
			if (trackSprites && VisibleSpriteTracker.trackingOnRenderThread()) {
				cached.stampSprites(start, end);
			}
			endAddr = writeCachedItemRun(address, stride, pose, access.ephemera$trustedNormals(), cached,
				start, end, runDirMask, tintLayers, lightCoords, packedOverlay, packedBaseLight, overlayLow, baseOverlayAndLight,
				recordForFoil);
		} else {
			endAddr = writeGenericItemRun(address, stride, pose, access.ephemera$trustedNormals(), quads,
				cached != null ? cached.array : null, cached != null ? cached.slanted : null,
				start, end, tintLayers, lightCoords, packedOverlay, packedBaseLight, overlayLow, baseOverlayAndLight, trackSprites);
		}
		FastVertexBuffer.finish(builder, endAddr - stride, count * 4);
		return true;
	}

	private static boolean allPositionsValid(List<BakedQuad> quads, BakedQuad[] array, int start, int end) {
		for (int i = start; i < end; i++) {
			BakedQuad q = array != null ? array[i] : quads.get(i);
			if (q.position0() == null || q.position1() == null || q.position2() == null || q.position3() == null) {
				return false;
			}
		}
		return true;
	}

	private static int[] fillCardinalNormals(Matrix3f normalMat, boolean trusted, int mask) {
		int[] normals = decalScratch().itemNormal;
		for (int d = 0; d < 6; d++) {
			if ((mask & (1 << d)) != 0) {
				normals[d] = FastVertexTransforms.cardinalNormal(normalMat, trusted, DIRECTIONS[d]);
			}
		}
		return normals;
	}

	private static long writeCachedItemRun(long address, int stride, PoseStack.Pose pose, boolean trusted,
			CachedItemQuadList cached, int start, int end, int runDirMask, int[] tintLayers, int lightCoords,
			int packedOverlay, int packedBaseLight, long overlayLow, long baseOverlayAndLight, boolean recordForFoil) {
		CachedItemQuadList.FastMeta meta = cached.fastMeta();
		if (cached.slanted == null && meta.emissions == null
			&& (meta.tintIndices == null || tintLayers == null || tintLayers.length == 0)) {
			int count = end - start;
			Matrix4f mat = pose.pose();
			Matrix3f nMat = pose.normal();
			if (count <= ITEM_CACHE_MAX_QUADS && isRenderThreadFast()) {
				int byteLen = count * 4 * stride;
				ItemRunCacheEntry entry = ITEM_RUN_CACHE[itemCacheSlot(cached, start, 0)];
				if (entry.matchesEntity(cached, start, end, stride, -1, packedOverlay, packedBaseLight, trusted, mat, nMat)) {
					MemoryUtil.memCopy(entry.addr, address, byteLen);
					recordGroupedBaseHit();
					lastBaseRunEntry = entry;
					return address + byteLen;
				}
				boolean admitCache = recordGroupedBaseMissAndShouldAdmit();
				int mask = runDirMask >= 0 ? runDirMask : meta.dirMask;
				int[] normals = fillCardinalNormals(nMat, trusted, mask);
				long xyzOut = (recordForFoil && inItemGroup) ? reserveGroupXyz(cached, start, end, mat) : 0L;
				long endAddr = xyzOut != 0L
					? writeCachedEntityUniformAndSaveXyz(address, stride, xyzOut, mat, meta, normals, start, end,
						-1, packedOverlay, packedBaseLight, baseOverlayAndLight)
					: writeCachedEntityUniform(address, stride, mat, meta, normals, start, end,
						-1, packedOverlay, packedBaseLight, baseOverlayAndLight);
				// Avoid thrashing the 4-slot cache with wasted memCopys across moving multi-item groups,
				// while periodically probing so subsequent static groups recover cache hits.
				if (admitCache && entry.ensureCapacity(byteLen)) {
					MemoryUtil.memCopy(address, entry.addr, byteLen);
					entry.cached = cached;
					entry.start = start;
					entry.end = end;
					entry.layoutId = 0;
					entry.stride = stride;
					entry.packedColor = -1;
					entry.packedOverlay = packedOverlay;
					entry.packedLight = packedBaseLight;
					entry.trusted = trusted;
					entry.byteLen = byteLen;
					entry.storePose(mat);
					entry.storeNormal(nMat);
					lastBaseRunEntry = entry;
				}
				return endAddr;
			}
			int mask = runDirMask >= 0 ? runDirMask : meta.dirMask;
			int[] normals = fillCardinalNormals(nMat, trusted, mask);
			return writeCachedEntityUniform(address, stride, mat, meta, normals, start, end,
				-1, packedOverlay, packedBaseLight, baseOverlayAndLight);
		}
		int mask = runDirMask >= 0 ? runDirMask : meta.dirMask;
		int[] normals = fillCardinalNormals(pose.normal(), trusted, mask);
		return writeCachedItemComplex(address, stride, pose.pose(), pose.normal(), trusted, meta, cached.slanted,
			normals, start, end, tintLayers, lightCoords, packedOverlay, packedBaseLight, overlayLow, baseOverlayAndLight);
	}

	private static long writeCachedEntityUniformAndSaveXyz(long address, int stride, long xyzOut, Matrix4f matrix,
			CachedItemQuadList.FastMeta meta, int[] normals, int start, int end,
			int packedColor, int packedOverlay, int packedBaseLight, long baseOverlayAndLight) {
		int props = matrix.properties();
		if ((props & Matrix4fc.PROPERTY_IDENTITY) != 0) {
			float[] xyz = meta.xyz;
			long[] packedUvs = meta.packedUvs;
			byte[] dirOrdinals = meta.dirOrdinals;
			for (int i = start; i < end; i++) {
				int normal = normals[dirOrdinals[i]];
				int offset = i << 2;
				int x = i * 12;
				for (int v = 0; v < 4; v++) {
					float px = xyz[x + v * 3], py = xyz[x + v * 3 + 1], pz = xyz[x + v * 3 + 2];
					FastVertexBuffer.position(address, px, py, pz);
					FastVertexBuffer.position(xyzOut, px, py, pz);
					writeEntityPackedUv(address, packedColor, packedUvs[offset + v], packedOverlay, packedBaseLight, baseOverlayAndLight, normal);
					address += stride;
					xyzOut += 12L;
				}
			}
			return address;
		}
		if ((props & Matrix4fc.PROPERTY_TRANSLATION) != 0) {
			float m30 = matrix.m30(), m31 = matrix.m31(), m32 = matrix.m32();
			float[] xyz = meta.xyz;
			long[] packedUvs = meta.packedUvs;
			byte[] dirOrdinals = meta.dirOrdinals;
			for (int i = start; i < end; i++) {
				int normal = normals[dirOrdinals[i]];
				int offset = i << 2;
				int x = i * 12;
				for (int v = 0; v < 4; v++) {
					float px = xyz[x + v * 3] + m30, py = xyz[x + v * 3 + 1] + m31, pz = xyz[x + v * 3 + 2] + m32;
					FastVertexBuffer.position(address, px, py, pz);
					FastVertexBuffer.position(xyzOut, px, py, pz);
					writeEntityPackedUv(address, packedColor, packedUvs[offset + v], packedOverlay, packedBaseLight, baseOverlayAndLight, normal);
					address += stride;
					xyzOut += 12L;
				}
			}
			return address;
		}
		return writeCachedEntityMatrixAndSaveXyz(address, stride, xyzOut, matrix, meta.xyz, meta.packedUvs, meta.dirOrdinals,
			normals, start, end, packedColor, packedOverlay, packedBaseLight, baseOverlayAndLight);
	}

	private static long writeCachedEntityMatrixAndSaveXyz(long address, int stride, long xyzOut, Matrix4f matrix,
			float[] xyz, long[] packedUvs, byte[] dirOrdinals, int[] normals, int start, int end,
			int packedColor, int packedOverlay, int packedBaseLight, long baseOverlayAndLight) {
		float m00 = matrix.m00(), m01 = matrix.m01(), m02 = matrix.m02();
		float m10 = matrix.m10(), m11 = matrix.m11(), m12 = matrix.m12();
		float m20 = matrix.m20(), m21 = matrix.m21(), m22 = matrix.m22();
		float m30 = matrix.m30(), m31 = matrix.m31(), m32 = matrix.m32();
		for (int i = start; i < end; i++) {
			int normal = normals[dirOrdinals[i]];
			int offset = i << 2;
			int x = i * 12;
			float x0 = xyz[x], y0 = xyz[x + 1], z0 = xyz[x + 2];
			float tx0 = fma(m00, x0, fma(m10, y0, fma(m20, z0, m30)));
			float ty0 = fma(m01, x0, fma(m11, y0, fma(m21, z0, m31)));
			float tz0 = fma(m02, x0, fma(m12, y0, fma(m22, z0, m32)));
			FastVertexBuffer.position(address, tx0, ty0, tz0);
			FastVertexBuffer.position(xyzOut, tx0, ty0, tz0);
			writeEntityPackedUv(address, packedColor, packedUvs[offset], packedOverlay, packedBaseLight, baseOverlayAndLight, normal);
			address += stride; xyzOut += 12L;

			float x1 = xyz[x + 3], y1 = xyz[x + 4], z1 = xyz[x + 5];
			float tx1 = fma(m00, x1, fma(m10, y1, fma(m20, z1, m30)));
			float ty1 = fma(m01, x1, fma(m11, y1, fma(m21, z1, m31)));
			float tz1 = fma(m02, x1, fma(m12, y1, fma(m22, z1, m32)));
			FastVertexBuffer.position(address, tx1, ty1, tz1);
			FastVertexBuffer.position(xyzOut, tx1, ty1, tz1);
			writeEntityPackedUv(address, packedColor, packedUvs[offset + 1], packedOverlay, packedBaseLight, baseOverlayAndLight, normal);
			address += stride; xyzOut += 12L;

			float x2 = xyz[x + 6], y2 = xyz[x + 7], z2 = xyz[x + 8];
			float tx2 = fma(m00, x2, fma(m10, y2, fma(m20, z2, m30)));
			float ty2 = fma(m01, x2, fma(m11, y2, fma(m21, z2, m31)));
			float tz2 = fma(m02, x2, fma(m12, y2, fma(m22, z2, m32)));
			FastVertexBuffer.position(address, tx2, ty2, tz2);
			FastVertexBuffer.position(xyzOut, tx2, ty2, tz2);
			writeEntityPackedUv(address, packedColor, packedUvs[offset + 2], packedOverlay, packedBaseLight, baseOverlayAndLight, normal);
			address += stride; xyzOut += 12L;

			float x3 = xyz[x + 9], y3 = xyz[x + 10], z3 = xyz[x + 11];
			float tx3 = fma(m00, x3, fma(m10, y3, fma(m20, z3, m30)));
			float ty3 = fma(m01, x3, fma(m11, y3, fma(m21, z3, m31)));
			float tz3 = fma(m02, x3, fma(m12, y3, fma(m22, z3, m32)));
			FastVertexBuffer.position(address, tx3, ty3, tz3);
			FastVertexBuffer.position(xyzOut, tx3, ty3, tz3);
			writeEntityPackedUv(address, packedColor, packedUvs[offset + 3], packedOverlay, packedBaseLight, baseOverlayAndLight, normal);
			address += stride; xyzOut += 12L;
		}
		return address;
	}

	private static long writeCachedEntityUniform(long address, int stride, Matrix4f matrix,
			CachedItemQuadList.FastMeta meta, int[] normals, int start, int end,
			int packedColor, int packedOverlay, int packedBaseLight, long baseOverlayAndLight) {
		int props = matrix.properties();
		if ((props & Matrix4fc.PROPERTY_IDENTITY) != 0) {
			return writeCachedEntityIdentity(address, stride, meta.xyz, meta.packedUvs, meta.dirOrdinals, normals,
				start, end, packedColor, packedOverlay, packedBaseLight, baseOverlayAndLight);
		}
		if ((props & Matrix4fc.PROPERTY_TRANSLATION) != 0) {
			return writeCachedEntityTranslation(address, stride, matrix.m30(), matrix.m31(), matrix.m32(),
				meta.xyz, meta.packedUvs, meta.dirOrdinals, normals,
				start, end, packedColor, packedOverlay, packedBaseLight, baseOverlayAndLight);
		}
		return writeCachedEntityMatrix(address, stride, matrix, meta.xyz, meta.packedUvs, meta.dirOrdinals, normals,
			start, end, packedColor, packedOverlay, packedBaseLight, baseOverlayAndLight);
	}

	private static long writeCachedEntityIdentity(long address, int stride, float[] xyz, long[] packedUvs,
			byte[] dirOrdinals, int[] normals, int start, int end,
			int packedColor, int packedOverlay, int packedBaseLight, long baseOverlayAndLight) {
		for (int i = start; i < end; i++) {
			int normal = normals[dirOrdinals[i]];
			int offset = i << 2;
			int x = i * 12;
			FastVertexBuffer.position(address, xyz[x], xyz[x + 1], xyz[x + 2]);
			writeEntityPackedUv(address, packedColor, packedUvs[offset], packedOverlay, packedBaseLight, baseOverlayAndLight, normal);
			address += stride;

			FastVertexBuffer.position(address, xyz[x + 3], xyz[x + 4], xyz[x + 5]);
			writeEntityPackedUv(address, packedColor, packedUvs[offset + 1], packedOverlay, packedBaseLight, baseOverlayAndLight, normal);
			address += stride;

			FastVertexBuffer.position(address, xyz[x + 6], xyz[x + 7], xyz[x + 8]);
			writeEntityPackedUv(address, packedColor, packedUvs[offset + 2], packedOverlay, packedBaseLight, baseOverlayAndLight, normal);
			address += stride;

			FastVertexBuffer.position(address, xyz[x + 9], xyz[x + 10], xyz[x + 11]);
			writeEntityPackedUv(address, packedColor, packedUvs[offset + 3], packedOverlay, packedBaseLight, baseOverlayAndLight, normal);
			address += stride;
		}
		return address;
	}

	private static long writeCachedEntityTranslation(long address, int stride, float m30, float m31, float m32,
			float[] xyz, long[] packedUvs, byte[] dirOrdinals, int[] normals, int start, int end,
			int packedColor, int packedOverlay, int packedBaseLight, long baseOverlayAndLight) {
		for (int i = start; i < end; i++) {
			int normal = normals[dirOrdinals[i]];
			int offset = i << 2;
			int x = i * 12;
			FastVertexBuffer.position(address, xyz[x] + m30, xyz[x + 1] + m31, xyz[x + 2] + m32);
			writeEntityPackedUv(address, packedColor, packedUvs[offset], packedOverlay, packedBaseLight, baseOverlayAndLight, normal);
			address += stride;

			FastVertexBuffer.position(address, xyz[x + 3] + m30, xyz[x + 4] + m31, xyz[x + 5] + m32);
			writeEntityPackedUv(address, packedColor, packedUvs[offset + 1], packedOverlay, packedBaseLight, baseOverlayAndLight, normal);
			address += stride;

			FastVertexBuffer.position(address, xyz[x + 6] + m30, xyz[x + 7] + m31, xyz[x + 8] + m32);
			writeEntityPackedUv(address, packedColor, packedUvs[offset + 2], packedOverlay, packedBaseLight, baseOverlayAndLight, normal);
			address += stride;

			FastVertexBuffer.position(address, xyz[x + 9] + m30, xyz[x + 10] + m31, xyz[x + 11] + m32);
			writeEntityPackedUv(address, packedColor, packedUvs[offset + 3], packedOverlay, packedBaseLight, baseOverlayAndLight, normal);
			address += stride;
		}
		return address;
	}

	private static long writeCachedEntityMatrix(long address, int stride, Matrix4f matrix,
			float[] xyz, long[] packedUvs, byte[] dirOrdinals, int[] normals, int start, int end,
			int packedColor, int packedOverlay, int packedBaseLight, long baseOverlayAndLight) {
		float m00 = matrix.m00(), m01 = matrix.m01(), m02 = matrix.m02();
		float m10 = matrix.m10(), m11 = matrix.m11(), m12 = matrix.m12();
		float m20 = matrix.m20(), m21 = matrix.m21(), m22 = matrix.m22();
		float m30 = matrix.m30(), m31 = matrix.m31(), m32 = matrix.m32();
		for (int i = start; i < end; i++) {
			int normal = normals[dirOrdinals[i]];
			int offset = i << 2;
			int x = i * 12;
			float x0 = xyz[x], y0 = xyz[x + 1], z0 = xyz[x + 2];
			FastVertexBuffer.position(address,
				fma(m00, x0, fma(m10, y0, fma(m20, z0, m30))),
				fma(m01, x0, fma(m11, y0, fma(m21, z0, m31))),
				fma(m02, x0, fma(m12, y0, fma(m22, z0, m32))));
			writeEntityPackedUv(address, packedColor, packedUvs[offset], packedOverlay, packedBaseLight, baseOverlayAndLight, normal);
			address += stride;

			float x1 = xyz[x + 3], y1 = xyz[x + 4], z1 = xyz[x + 5];
			FastVertexBuffer.position(address,
				fma(m00, x1, fma(m10, y1, fma(m20, z1, m30))),
				fma(m01, x1, fma(m11, y1, fma(m21, z1, m31))),
				fma(m02, x1, fma(m12, y1, fma(m22, z1, m32))));
			writeEntityPackedUv(address, packedColor, packedUvs[offset + 1], packedOverlay, packedBaseLight, baseOverlayAndLight, normal);
			address += stride;

			float x2 = xyz[x + 6], y2 = xyz[x + 7], z2 = xyz[x + 8];
			FastVertexBuffer.position(address,
				fma(m00, x2, fma(m10, y2, fma(m20, z2, m30))),
				fma(m01, x2, fma(m11, y2, fma(m21, z2, m31))),
				fma(m02, x2, fma(m12, y2, fma(m22, z2, m32))));
			writeEntityPackedUv(address, packedColor, packedUvs[offset + 2], packedOverlay, packedBaseLight, baseOverlayAndLight, normal);
			address += stride;

			float x3 = xyz[x + 9], y3 = xyz[x + 10], z3 = xyz[x + 11];
			FastVertexBuffer.position(address,
				fma(m00, x3, fma(m10, y3, fma(m20, z3, m30))),
				fma(m01, x3, fma(m11, y3, fma(m21, z3, m31))),
				fma(m02, x3, fma(m12, y3, fma(m22, z3, m32))));
			writeEntityPackedUv(address, packedColor, packedUvs[offset + 3], packedOverlay, packedBaseLight, baseOverlayAndLight, normal);
			address += stride;
		}
		return address;
	}

	private static long writeCachedItemComplex(long address, int stride, Matrix4f matrix, Matrix3f normalMat,
			boolean trusted, CachedItemQuadList.FastMeta meta, Vector3fc[] slanted, int[] normals, int start, int end,
			int[] tintLayers, int lightCoords, int packedOverlay, int packedBaseLight, long overlayLow, long baseOverlayAndLight) {
		Vector3fc[] positions = meta.positions;
		long[] packedUvs = meta.packedUvs;
		byte[] dirOrdinals = meta.dirOrdinals;
		int[] tintIndices = meta.tintIndices;
		byte[] emissions = meta.emissions;
		int props = matrix.properties();
		for (int i = start; i < end; i++) {
			int packedColor = -1;
			if (tintIndices != null) {
				int ti = tintIndices[i];
				if (ti >= 0 && ti < tintLayers.length) {
					packedColor = FastVertexBuffer.packColor(tintLayers[ti]);
				}
			}
			int packedLight = packedBaseLight;
			long overlayAndLight = baseOverlayAndLight;
			if (emissions != null) {
				int em = emissions[i] & 0xFF;
				if (em != 0) {
					packedLight = FastVertexBuffer.packUv(LightCoordsUtil.lightCoordsWithEmission(lightCoords, em));
					overlayAndLight = overlayLow | ((long) packedLight << 32);
				}
			}
			int normal = slanted != null && slanted[i] != null
				? FastVertexTransforms.normal(normalMat, trusted, slanted[i].x(), slanted[i].y(), slanted[i].z())
				: normals[dirOrdinals[i]];
			int offset = i << 2;
			for (int v = 0; v < 4; v++, address += stride) {
				Vector3fc p = positions[offset + v];
				FastVertexTransforms.position(address, matrix, props, p.x(), p.y(), p.z());
				writeEntityPackedUv(address, packedColor, packedUvs[offset + v], packedOverlay, packedLight, overlayAndLight, normal);
			}
		}
		return address;
	}

	private static long writeGenericItemRun(long address, int stride, PoseStack.Pose pose, boolean trusted,
			List<BakedQuad> quads, BakedQuad[] array, Vector3fc[] slanted, int start, int end, int[] tintLayers,
			int lightCoords, int packedOverlay, int packedBaseLight, long overlayLow, long baseOverlayAndLight, boolean trackSprites) {
		Matrix4f matrix = pose.pose();
		int props = matrix.properties();
		Matrix3f normalMat = pose.normal();
		int[] normals = decalScratch().itemNormal;
		int normalMask = 0;
		TextureAtlasSprite lastSprite = null;
		for (int i = start; i < end; i++) {
			BakedQuad q = array != null ? array[i] : quads.get(i);
			BakedQuad.MaterialInfo info = q.materialInfo();
			if (trackSprites && info.sprite() != lastSprite) {
				lastSprite = info.sprite();
				VisibleSpriteTracker.markExternalSpriteRenderThread(lastSprite);
			}
			int packedColor = -1;
			if (info.isTinted()) {
				int ti = info.tintIndex();
				if (ti >= 0 && ti < tintLayers.length) {
					packedColor = FastVertexBuffer.packColor(tintLayers[ti]);
				}
			}
			int emission = info.lightEmission();
			int packedLight = packedBaseLight;
			long overlayAndLight = baseOverlayAndLight;
			if (emission != 0) {
				packedLight = FastVertexBuffer.packUv(LightCoordsUtil.lightCoordsWithEmission(lightCoords, emission));
				overlayAndLight = overlayLow | ((long) packedLight << 32);
			}
			int dirOrd = q.direction().ordinal();
			int bit = 1 << dirOrd;
			int normal;
			if (slanted != null && slanted[i] != null) {
				Vector3fc face = slanted[i];
				normal = FastVertexTransforms.normal(normalMat, trusted, face.x(), face.y(), face.z());
			} else if ((normalMask & bit) == 0) {
				normal = FastVertexTransforms.cardinalNormal(normalMat, trusted, q.direction());
				normals[dirOrd] = normal;
				normalMask |= bit;
			} else {
				normal = normals[dirOrd];
			}
			Vector3fc p0 = q.position0();
			FastVertexTransforms.position(address, matrix, props, p0.x(), p0.y(), p0.z());
			writeEntityPackedUv(address, packedColor, q.packedUV0(), packedOverlay, packedLight, overlayAndLight, normal);
			address += stride;

			Vector3fc p1 = q.position1();
			FastVertexTransforms.position(address, matrix, props, p1.x(), p1.y(), p1.z());
			writeEntityPackedUv(address, packedColor, q.packedUV1(), packedOverlay, packedLight, overlayAndLight, normal);
			address += stride;

			Vector3fc p2 = q.position2();
			FastVertexTransforms.position(address, matrix, props, p2.x(), p2.y(), p2.z());
			writeEntityPackedUv(address, packedColor, q.packedUV2(), packedOverlay, packedLight, overlayAndLight, normal);
			address += stride;

			Vector3fc p3 = q.position3();
			FastVertexTransforms.position(address, matrix, props, p3.x(), p3.y(), p3.z());
			writeEntityPackedUv(address, packedColor, q.packedUV3(), packedOverlay, packedLight, overlayAndLight, normal);
			address += stride;
		}
		return address;
	}

	/**
	 * Batched fast path for standard item enchantment glint ({@code FoilType.STANDARD}), using
	 * uniform {@code QuadInstance} state across the contiguous glint run.
	 */
	public static boolean writeFoilRun(VertexConsumer consumer, PoseStack.Pose pose, List<BakedQuad> quads,
			int start, int end, QuadInstance instance) {
		return writeFoilRun(consumer, pose, quads, start, end, -1, instance);
	}

	public static boolean writeFoilRun(VertexConsumer consumer, PoseStack.Pose pose, CachedItemQuadList cached,
			int start, int end, int runDirMask, QuadInstance instance) {
		return writeFoilRun(consumer, pose, (List<BakedQuad>) cached, start, end, runDirMask, instance);
	}

	private static boolean writeFoilRun(VertexConsumer consumer, PoseStack.Pose pose, List<BakedQuad> quads,
			int start, int end, int runDirMask, QuadInstance instance) {
		int count = end - start;
		if (count <= 0 || pose == null || !((Object) pose instanceof PoseAccess access)) {
			return false;
		}
		if (consumer instanceof SheetedDecal decal) {
			return writeSheetedDecalRun(decal, pose, quads, start, end, instance);
		}
		FastBufferState builder = FastVertexBuffer.access(consumer);
		FastVertexLayout layout = FastVertexBuffer.layout(builder);
		if (layout != FastVertexLayout.ENTITY && layout != FastVertexLayout.POSITION_TEX) {
			return false;
		}
		CachedItemQuadList cached = quads instanceof CachedItemQuadList c ? c : null;
		if (cached == null || !cached.allPositionsNonNull) {
			if (!allPositionsValid(quads, cached != null ? cached.array : null, start, end)) {
				return false;
			}
		}
		long address = FastVertexBuffer.reserve(builder, layout, count * 4);
		if (address == 0L) {
			return false;
		}
		int stride = layout.stride;
		CachedItemQuadList.FastMeta meta = cached != null && cached.allPositionsNonNull ? cached.fastMeta() : null;
		long endAddr;
		if (layout == FastVertexLayout.POSITION_TEX) {
			endAddr = meta != null
				? writeFoilPosTexCached(address, stride, pose.pose(), cached, meta, start, end)
				: writeFoilPosTexGeneric(address, stride, pose.pose(), quads, cached != null ? cached.array : null, start, end);
		} else {
			int packedColor = FastVertexBuffer.packColor(instance.getColor(0));
			int baseLight = instance.getLightCoords(0);
			int packedBaseLight = FastVertexBuffer.packUv(baseLight);
			int packedOverlay = FastVertexBuffer.packUv(instance.overlayCoords());
			long overlayLow = packedOverlay & 0xFFFFFFFFL;
			long baseOverlayAndLight = overlayLow | ((long) packedBaseLight << 32);
			if (meta != null && meta.emissions == null) {
				int mask = runDirMask >= 0 ? runDirMask : meta.dirMask;
				int[] normals = fillCardinalNormals(pose.normal(), access.ephemera$trustedNormals(), mask);
				endAddr = writeCachedEntityUniform(address, stride, pose.pose(), meta, normals, start, end,
					packedColor, packedOverlay, packedBaseLight, baseOverlayAndLight);
			} else {
				endAddr = writeFoilEntityGeneric(address, stride, pose, access.ephemera$trustedNormals(), quads,
					cached != null ? cached.array : null, start, end,
					packedColor, baseLight, packedOverlay, packedBaseLight, overlayLow, baseOverlayAndLight);
			}
		}
		FastVertexBuffer.finish(builder, endAddr - stride, count * 4);
		return true;
	}

	private static long writeFoilPosTexCached(long address, int stride, Matrix4f matrix,
			CachedItemQuadList cached, CachedItemQuadList.FastMeta meta, int start, int end) {
		int count = end - start;
		long[] packedUvs = meta.packedUvs;
		if (count <= ITEM_CACHE_MAX_QUADS && isRenderThreadFast()) {
			int byteLen = count * 4 * stride;
			ItemRunCacheEntry entry = ITEM_RUN_CACHE[itemCacheSlot(cached, start, 1)];
			if (entry.matchesPosTex(cached, start, end, stride, matrix)) {
				MemoryUtil.memCopy(entry.addr, address, byteLen);
				return address + byteLen;
			}
			// Fast path for ItemFeatureRenderer.buildGroup(): copy exact transformed (tx, ty, tz)
			// recorded during loop 1 (base pass) with zero matrix math and zero cache thrashing.
			long endAddr;
			long xyzSrc = (inItemGroup && groupRunCount > 0) ? findGroupXyz(cached, start, end, matrix) : 0L;
			if (xyzSrc != 0L) {
				endAddr = writeFoilPosTexFromBase(address, stride, xyzSrc, 12, packedUvs, start, end);
			} else {
				// If the matching base run was just transformed on this exact pose, copy its transformed
				// (tx, ty, tz) straight from L1-hot off-heap memory with zero matrix math.
				ItemRunCacheEntry base = lastBaseRunEntry;
				if (base != null && base.addr != 0L && base.cached == cached && base.start == start
					&& base.end == end && base.layoutId == 0 && base.matchesPose(matrix)) {
					endAddr = writeFoilPosTexFromBase(address, stride, base.addr, base.stride, packedUvs, start, end);
				} else {
					endAddr = writeFoilPosTexCompute(address, stride, matrix, meta.xyz, packedUvs, start, end);
				}
			}
			if (allowsGroupedFoilAdmission() && entry.ensureCapacity(byteLen)) {
				MemoryUtil.memCopy(address, entry.addr, byteLen);
				entry.cached = cached;
				entry.start = start;
				entry.end = end;
				entry.layoutId = 1;
				entry.stride = stride;
				entry.byteLen = byteLen;
				entry.storePose(matrix);
			}
			return endAddr;
		}
		return writeFoilPosTexCompute(address, stride, matrix, meta.xyz, packedUvs, start, end);
	}

	private static long writeFoilPosTexFromBase(long address, int stride, long baseAddr, int baseStride,
			long[] packedUvs, int start, int end) {
		for (int i = start; i < end; i++) {
			int offset = i << 2;
			MemoryUtil.memPutLong(address, MemoryUtil.memGetLong(baseAddr));
			MemoryUtil.memPutInt(address + 8, MemoryUtil.memGetInt(baseAddr + 8));
			writePosTexUvOnly(address, packedUvs[offset]);
			address += stride; baseAddr += baseStride;

			MemoryUtil.memPutLong(address, MemoryUtil.memGetLong(baseAddr));
			MemoryUtil.memPutInt(address + 8, MemoryUtil.memGetInt(baseAddr + 8));
			writePosTexUvOnly(address, packedUvs[offset + 1]);
			address += stride; baseAddr += baseStride;

			MemoryUtil.memPutLong(address, MemoryUtil.memGetLong(baseAddr));
			MemoryUtil.memPutInt(address + 8, MemoryUtil.memGetInt(baseAddr + 8));
			writePosTexUvOnly(address, packedUvs[offset + 2]);
			address += stride; baseAddr += baseStride;

			MemoryUtil.memPutLong(address, MemoryUtil.memGetLong(baseAddr));
			MemoryUtil.memPutInt(address + 8, MemoryUtil.memGetInt(baseAddr + 8));
			writePosTexUvOnly(address, packedUvs[offset + 3]);
			address += stride; baseAddr += baseStride;
		}
		return address;
	}

	private static long writeFoilPosTexCompute(long address, int stride, Matrix4f matrix,
			float[] xyz, long[] packedUvs, int start, int end) {
		int props = matrix.properties();
		if ((props & Matrix4fc.PROPERTY_IDENTITY) != 0) {
			for (int i = start; i < end; i++) {
				int offset = i << 2;
				int x = i * 12;
				writePosTex(address, xyz[x], xyz[x + 1], xyz[x + 2], packedUvs[offset]); address += stride;
				writePosTex(address, xyz[x + 3], xyz[x + 4], xyz[x + 5], packedUvs[offset + 1]); address += stride;
				writePosTex(address, xyz[x + 6], xyz[x + 7], xyz[x + 8], packedUvs[offset + 2]); address += stride;
				writePosTex(address, xyz[x + 9], xyz[x + 10], xyz[x + 11], packedUvs[offset + 3]); address += stride;
			}
			return address;
		}
		if ((props & Matrix4fc.PROPERTY_TRANSLATION) != 0) {
			float m30 = matrix.m30(), m31 = matrix.m31(), m32 = matrix.m32();
			for (int i = start; i < end; i++) {
				int offset = i << 2;
				int x = i * 12;
				writePosTex(address, xyz[x] + m30, xyz[x + 1] + m31, xyz[x + 2] + m32, packedUvs[offset]); address += stride;
				writePosTex(address, xyz[x + 3] + m30, xyz[x + 4] + m31, xyz[x + 5] + m32, packedUvs[offset + 1]); address += stride;
				writePosTex(address, xyz[x + 6] + m30, xyz[x + 7] + m31, xyz[x + 8] + m32, packedUvs[offset + 2]); address += stride;
				writePosTex(address, xyz[x + 9] + m30, xyz[x + 10] + m31, xyz[x + 11] + m32, packedUvs[offset + 3]); address += stride;
			}
			return address;
		}
		return writeFoilPosTexCachedMatrix(address, stride, matrix, xyz, packedUvs, start, end);
	}

	private static long writeFoilPosTexCachedMatrix(long address, int stride, Matrix4f matrix,
			float[] xyz, long[] packedUvs, int start, int end) {
		float m00 = matrix.m00(), m01 = matrix.m01(), m02 = matrix.m02();
		float m10 = matrix.m10(), m11 = matrix.m11(), m12 = matrix.m12();
		float m20 = matrix.m20(), m21 = matrix.m21(), m22 = matrix.m22();
		float m30 = matrix.m30(), m31 = matrix.m31(), m32 = matrix.m32();
		for (int i = start; i < end; i++) {
			int offset = i << 2;
			int x = i * 12;
			float x0 = xyz[x], y0 = xyz[x + 1], z0 = xyz[x + 2];
			writePosTex(address, fma(m00, x0, fma(m10, y0, fma(m20, z0, m30))),
				fma(m01, x0, fma(m11, y0, fma(m21, z0, m31))),
				fma(m02, x0, fma(m12, y0, fma(m22, z0, m32))), packedUvs[offset]); address += stride;
			float x1 = xyz[x + 3], y1 = xyz[x + 4], z1 = xyz[x + 5];
			writePosTex(address, fma(m00, x1, fma(m10, y1, fma(m20, z1, m30))),
				fma(m01, x1, fma(m11, y1, fma(m21, z1, m31))),
				fma(m02, x1, fma(m12, y1, fma(m22, z1, m32))), packedUvs[offset + 1]); address += stride;
			float x2 = xyz[x + 6], y2 = xyz[x + 7], z2 = xyz[x + 8];
			writePosTex(address, fma(m00, x2, fma(m10, y2, fma(m20, z2, m30))),
				fma(m01, x2, fma(m11, y2, fma(m21, z2, m31))),
				fma(m02, x2, fma(m12, y2, fma(m22, z2, m32))), packedUvs[offset + 2]); address += stride;
			float x3 = xyz[x + 9], y3 = xyz[x + 10], z3 = xyz[x + 11];
			writePosTex(address, fma(m00, x3, fma(m10, y3, fma(m20, z3, m30))),
				fma(m01, x3, fma(m11, y3, fma(m21, z3, m31))),
				fma(m02, x3, fma(m12, y3, fma(m22, z3, m32))), packedUvs[offset + 3]); address += stride;
		}
		return address;
	}

	private static long writeFoilPosTexGeneric(long address, int stride, Matrix4f matrix,
			List<BakedQuad> quads, BakedQuad[] array, int start, int end) {
		int props = matrix.properties();
		for (int i = start; i < end; i++) {
			BakedQuad q = array != null ? array[i] : quads.get(i);
			Vector3fc p0 = q.position0();
			FastVertexTransforms.position(address, matrix, props, p0.x(), p0.y(), p0.z());
			writePosTexUvOnly(address, q.packedUV0()); address += stride;
			Vector3fc p1 = q.position1();
			FastVertexTransforms.position(address, matrix, props, p1.x(), p1.y(), p1.z());
			writePosTexUvOnly(address, q.packedUV1()); address += stride;
			Vector3fc p2 = q.position2();
			FastVertexTransforms.position(address, matrix, props, p2.x(), p2.y(), p2.z());
			writePosTexUvOnly(address, q.packedUV2()); address += stride;
			Vector3fc p3 = q.position3();
			FastVertexTransforms.position(address, matrix, props, p3.x(), p3.y(), p3.z());
			writePosTexUvOnly(address, q.packedUV3()); address += stride;
		}
		return address;
	}

	private static void writePosTexUvOnly(long address, long uv) {
		if (FastVertexBuffer.LITTLE_ENDIAN) {
			FastVertexLayout.putLongUnaligned(address + 12, Long.rotateLeft(uv, 32));
		} else {
			org.lwjgl.system.MemoryUtil.memPutFloat(address + 12, UVPair.unpackU(uv));
			org.lwjgl.system.MemoryUtil.memPutFloat(address + 16, UVPair.unpackV(uv));
		}
	}

	private static long writeFoilEntityGeneric(long address, int stride, PoseStack.Pose pose, boolean trusted,
			List<BakedQuad> quads, BakedQuad[] array, int start, int end, int packedColor, int baseLight,
			int packedOverlay, int packedBaseLight, long overlayLow, long baseOverlayAndLight) {
		Matrix4f matrix = pose.pose();
		int props = matrix.properties();
		Matrix3f normalMat = pose.normal();
		int[] normals = decalScratch().itemNormal;
		int normalMask = 0;
		for (int i = start; i < end; i++) {
			BakedQuad q = array != null ? array[i] : quads.get(i);
			int emission = q.materialInfo().lightEmission();
			int packedLight = packedBaseLight;
			long overlayAndLight = baseOverlayAndLight;
			if (emission != 0) {
				packedLight = FastVertexBuffer.packUv(LightCoordsUtil.lightCoordsWithEmission(baseLight, emission));
				overlayAndLight = overlayLow | ((long) packedLight << 32);
			}
			int dirOrd = q.direction().ordinal();
			int bit = 1 << dirOrd;
			int normal;
			if ((normalMask & bit) == 0) {
				normal = FastVertexTransforms.cardinalNormal(normalMat, trusted, q.direction());
				normals[dirOrd] = normal;
				normalMask |= bit;
			} else {
				normal = normals[dirOrd];
			}
			Vector3fc p0 = q.position0();
			FastVertexTransforms.position(address, matrix, props, p0.x(), p0.y(), p0.z());
			writeEntityPackedUv(address, packedColor, q.packedUV0(), packedOverlay, packedLight, overlayAndLight, normal);
			address += stride;
			Vector3fc p1 = q.position1();
			FastVertexTransforms.position(address, matrix, props, p1.x(), p1.y(), p1.z());
			writeEntityPackedUv(address, packedColor, q.packedUV1(), packedOverlay, packedLight, overlayAndLight, normal);
			address += stride;
			Vector3fc p2 = q.position2();
			FastVertexTransforms.position(address, matrix, props, p2.x(), p2.y(), p2.z());
			writeEntityPackedUv(address, packedColor, q.packedUV2(), packedOverlay, packedLight, overlayAndLight, normal);
			address += stride;
			Vector3fc p3 = q.position3();
			FastVertexTransforms.position(address, matrix, props, p3.x(), p3.y(), p3.z());
			writeEntityPackedUv(address, packedColor, q.packedUV3(), packedOverlay, packedLight, overlayAndLight, normal);
			address += stride;
		}
		return address;
	}

	private static void writeEntityPackedUv(long address, int packedColor, long uv,
			int packedOverlay, int packedLight, long overlayAndLight, int normal) {
		if (FastVertexBuffer.LITTLE_ENDIAN) {
			FastVertexBuffer.attributesEntityPacked(address, packedColor, Long.rotateLeft(uv, 32), overlayAndLight, normal);
		} else {
			FastVertexBuffer.attributesEntity(address, packedColor, UVPair.unpackU(uv), UVPair.unpackV(uv), packedOverlay, packedLight, normal);
		}
	}

	private static void writePosTex(long address, float x, float y, float z, long uv) {
		FastVertexBuffer.position(address, x, y, z);
		if (FastVertexBuffer.LITTLE_ENDIAN) {
			FastVertexLayout.putLongUnaligned(address + 12, Long.rotateLeft(uv, 32));
		} else {
			org.lwjgl.system.MemoryUtil.memPutFloat(address + 12, UVPair.unpackU(uv));
			org.lwjgl.system.MemoryUtil.memPutFloat(address + 16, UVPair.unpackV(uv));
		}
	}

	private static boolean writeSheetedDecalRun(SheetedDecal decal, PoseStack.Pose pose, List<BakedQuad> quads,
			int start, int end, QuadInstance instance) {
		int count = end - start;
		if (count <= 0 || pose == null || !((Object) pose instanceof PoseAccess access)) {
			return false;
		}
		FastBufferState builder = FastVertexBuffer.access(decal.ephemera$delegate());
		FastVertexLayout layout = FastVertexBuffer.layout(builder);
		if (layout == null || !layout.model) {
			return false;
		}
		for (int i = start; i < end; i++) {
			BakedQuad q = quads.get(i);
			if (q.position0() == null || q.position1() == null || q.position2() == null || q.position3() == null) {
				return false;
			}
		}
		long address = FastVertexBuffer.reserve(builder, layout, count * 4);
		if (address == 0L) {
			return false;
		}
		Matrix3f normalMat = pose.normal();
		boolean trusted = access.ephemera$trustedNormals();
		Matrix3f invNorm = decal.ephemera$normalInversePose();
		float scale = decal.ephemera$textureScale();
		Matrix4f poseMat = pose.pose();
		int poseProps = poseMat.properties();
		boolean identity = (poseProps & Matrix4fc.PROPERTY_IDENTITY) != 0;
		boolean translation = !identity && (poseProps & Matrix4fc.PROPERTY_TRANSLATION) != 0;
		float m00 = 0, m01 = 0, m02 = 0, m10 = 0, m11 = 0, m12 = 0, m20 = 0, m21 = 0, m22 = 0;
		float m30 = 0, m31 = 0, m32 = 0;
		if (!identity) {
			m30 = poseMat.m30(); m31 = poseMat.m31(); m32 = poseMat.m32();
			if (!translation) {
				m00 = poseMat.m00(); m01 = poseMat.m01(); m02 = poseMat.m02();
				m10 = poseMat.m10(); m11 = poseMat.m11(); m12 = poseMat.m12();
				m20 = poseMat.m20(); m21 = poseMat.m21(); m22 = poseMat.m22();
			}
		}
		Matrix4f camInv = decal.ephemera$cameraInversePose();
		float c00 = camInv.m00(), c01 = camInv.m01(), c02 = camInv.m02();
		float c10 = camInv.m10(), c11 = camInv.m11(), c12 = camInv.m12();
		float c20 = camInv.m20(), c21 = camInv.m21(), c22 = camInv.m22();
		float c30 = camInv.m30(), c31 = camInv.m31(), c32 = camInv.m32();

		int packedOverlay = layout.overlay >= 0 ? FastVertexBuffer.packUv(instance.overlayCoords()) : 0;
		int baseLight = instance.getLightCoords(0);
		int packedBaseLight = layout.light >= 0 ? FastVertexBuffer.packUv(baseLight) : 0;
		boolean isEntity = layout == FastVertexLayout.ENTITY;
		boolean hasLight = layout.light >= 0;
		boolean hasNormal = layout.normal >= 0;
		int stride = layout.stride;

		// Lazily cache per-cardinal-direction packed normal and projected decal face ordinal (max 6 entries).
		int dirMask = 0;
		DecalScratch sc = decalScratch();
		int[] cachedNormal = sc.cachedNormal;
		int[] cachedDecalOrd = sc.cachedDecalOrd;

		for (int qIdx = start; qIdx < end; qIdx++) {
			BakedQuad quad = quads.get(qIdx);
			int dirOrd = quad.direction().ordinal();
			int bit = 1 << dirOrd;
			int packedNormal;
			int ord;
			if ((dirMask & bit) == 0) {
				Vector3fc dirVec = quad.direction().getUnitVec3f();
				float dx = dirVec.x(), dy = dirVec.y(), dz = dirVec.z();
				float nx, ny, nz;
				if (dx == 0.0f && dz == 0.0f) {
					nx = normalMat.m10() * dy; ny = normalMat.m11() * dy; nz = normalMat.m12() * dy;
				} else if (dy == 0.0f && dz == 0.0f) {
					nx = normalMat.m00() * dx; ny = normalMat.m01() * dx; nz = normalMat.m02() * dx;
				} else if (dx == 0.0f && dy == 0.0f) {
					nx = normalMat.m20() * dz; ny = normalMat.m21() * dz; nz = normalMat.m22() * dz;
				} else {
					nx = fma(normalMat.m00(), dx, fma(normalMat.m10(), dy, normalMat.m20() * dz));
					ny = fma(normalMat.m01(), dx, fma(normalMat.m11(), dy, normalMat.m21() * dz));
					nz = fma(normalMat.m02(), dx, fma(normalMat.m12(), dy, normalMat.m22() * dz));
				}
				if (!trusted) {
					float inv = invsqrt(fma(nx, nx, fma(ny, ny, nz * nz)));
					nx *= inv; ny *= inv; nz *= inv;
				}
				packedNormal = hasNormal ? VertexPacking.normal(nx, ny, nz) : 0;
				float inx = fma(invNorm.m00(), nx, fma(invNorm.m10(), ny, invNorm.m20() * nz));
				float iny = fma(invNorm.m01(), nx, fma(invNorm.m11(), ny, invNorm.m21() * nz));
				float inz = fma(invNorm.m02(), nx, fma(invNorm.m12(), ny, invNorm.m22() * nz));
				ord = Direction.getApproximateNearest(inx, iny, inz).ordinal();
				cachedNormal[dirOrd] = packedNormal;
				cachedDecalOrd[dirOrd] = ord;
				dirMask |= bit;
			} else {
				packedNormal = cachedNormal[dirOrd];
				ord = cachedDecalOrd[dirOrd];
			}
			float ux = DECAL_UX[ord] * scale, uy = DECAL_UY[ord] * scale, uz = DECAL_UZ[ord] * scale;
			float vx = DECAL_VX[ord] * scale, vy = DECAL_VY[ord] * scale, vz = DECAL_VZ[ord] * scale;
			int emission = quad.materialInfo().lightEmission();
			int packedLight = !hasLight ? 0 : (emission == 0 ? packedBaseLight
				: FastVertexBuffer.packUv(LightCoordsUtil.lightCoordsWithEmission(baseLight, emission)));

			for (int i = 0; i < 4; i++, address += stride) {
				Vector3fc p = quad.position(i);
				float px, py, pz;
				if (identity) {
					px = p.x(); py = p.y(); pz = p.z();
				} else if (translation) {
					px = p.x() + m30; py = p.y() + m31; pz = p.z() + m32;
				} else {
					float rx = p.x(), ry = p.y(), rz = p.z();
					px = fma(m00, rx, fma(m10, ry, fma(m20, rz, m30)));
					py = fma(m01, rx, fma(m11, ry, fma(m21, rz, m31)));
					pz = fma(m02, rx, fma(m12, ry, fma(m22, rz, m32)));
				}
				FastVertexBuffer.position(address, px, py, pz);
				float wx = fma(c00, px, fma(c10, py, fma(c20, pz, c30)));
				float wy = fma(c01, px, fma(c11, py, fma(c21, pz, c31)));
				float wz = fma(c02, px, fma(c12, py, fma(c22, pz, c32)));
				float u = fma(ux, wx, fma(uy, wy, uz * wz));
				float v = fma(vx, wx, fma(vy, wy, vz * wz));
				if (isEntity) {
					FastVertexBuffer.attributesEntity(address, -1, u, v, packedOverlay, packedLight, packedNormal);
				} else {
					FastVertexBuffer.attributes(address, layout, -1, u, v, packedLight, packedOverlay, packedNormal);
				}
			}
		}
		FastVertexBuffer.finish(builder, address - stride, count * 4);
		return true;
	}

	public static boolean writeSheetedDecal(SheetedDecal decal, PoseStack.Pose pose, BakedQuad quad, QuadInstance instance) {
		if (pose == null || quad.position0() == null || quad.position1() == null
				|| quad.position2() == null || quad.position3() == null) {
			return false;
		}
		FastBufferState builder = FastVertexBuffer.access(decal.ephemera$delegate());
		FastVertexLayout layout = FastVertexBuffer.layout(builder);
		if (layout == null || !layout.model || !((Object) pose instanceof PoseAccess access)) {
			return false;
		}
		Vector3fc dirVec = quad.direction().getUnitVec3f();
		Matrix3f normalMat = pose.normal();
		float nx, ny, nz;
		float dx = dirVec.x(), dy = dirVec.y(), dz = dirVec.z();
		if (dx == 0.0f && dz == 0.0f) {
			nx = normalMat.m10() * dy; ny = normalMat.m11() * dy; nz = normalMat.m12() * dy;
		} else if (dy == 0.0f && dz == 0.0f) {
			nx = normalMat.m00() * dx; ny = normalMat.m01() * dx; nz = normalMat.m02() * dx;
		} else if (dx == 0.0f && dy == 0.0f) {
			nx = normalMat.m20() * dz; ny = normalMat.m21() * dz; nz = normalMat.m22() * dz;
		} else {
			nx = fma(normalMat.m00(), dx, fma(normalMat.m10(), dy, normalMat.m20() * dz));
			ny = fma(normalMat.m01(), dx, fma(normalMat.m11(), dy, normalMat.m21() * dz));
			nz = fma(normalMat.m02(), dx, fma(normalMat.m12(), dy, normalMat.m22() * dz));
		}
		if (!access.ephemera$trustedNormals()) {
			float inv = invsqrt(fma(nx, nx, fma(ny, ny, nz * nz)));
			nx *= inv; ny *= inv; nz *= inv;
		}
		int packedNormal = layout.normal >= 0 ? VertexPacking.normal(nx, ny, nz) : 0;

		Matrix3f invNorm = decal.ephemera$normalInversePose();
		float inx = fma(invNorm.m00(), nx, fma(invNorm.m10(), ny, invNorm.m20() * nz));
		float iny = fma(invNorm.m01(), nx, fma(invNorm.m11(), ny, invNorm.m21() * nz));
		float inz = fma(invNorm.m02(), nx, fma(invNorm.m12(), ny, invNorm.m22() * nz));
		int ord = Direction.getApproximateNearest(inx, iny, inz).ordinal();
		float scale = decal.ephemera$textureScale();
		float ux = DECAL_UX[ord] * scale, uy = DECAL_UY[ord] * scale, uz = DECAL_UZ[ord] * scale;
		float vx = DECAL_VX[ord] * scale, vy = DECAL_VY[ord] * scale, vz = DECAL_VZ[ord] * scale;

		Matrix4f poseMat = pose.pose();
		int poseProps = poseMat.properties();
		Matrix4f camInv = decal.ephemera$cameraInversePose();
		int emission = quad.materialInfo().lightEmission();
		int packedOverlay = layout.overlay >= 0 ? FastVertexBuffer.packUv(instance.overlayCoords()) : 0;
		// SheetedDecalTextureGenerator.setColor always writes -1 (opaque white).
		int packedWhite = -1;

		long address = FastVertexBuffer.reserve(builder, layout, 4);
		if (address == 0) {
			return false;
		}
		int stride = layout.stride;
		for (int i = 0; i < 4; i++, address += stride) {
			Vector3fc p = quad.position(i);
			float px, py, pz;
			if ((poseProps & Matrix4fc.PROPERTY_IDENTITY) != 0) {
				px = p.x(); py = p.y(); pz = p.z();
			} else if ((poseProps & Matrix4fc.PROPERTY_TRANSLATION) != 0) {
				px = p.x() + poseMat.m30(); py = p.y() + poseMat.m31(); pz = p.z() + poseMat.m32();
			} else {
				px = fma(poseMat.m00(), p.x(), fma(poseMat.m10(), p.y(), fma(poseMat.m20(), p.z(), poseMat.m30())));
				py = fma(poseMat.m01(), p.x(), fma(poseMat.m11(), p.y(), fma(poseMat.m21(), p.z(), poseMat.m31())));
				pz = fma(poseMat.m02(), p.x(), fma(poseMat.m12(), p.y(), fma(poseMat.m22(), p.z(), poseMat.m32())));
			}
			FastVertexBuffer.position(address, px, py, pz);

			float wx = fma(camInv.m00(), px, fma(camInv.m10(), py, fma(camInv.m20(), pz, camInv.m30())));
			float wy = fma(camInv.m01(), px, fma(camInv.m11(), py, fma(camInv.m21(), pz, camInv.m31())));
			float wz = fma(camInv.m02(), px, fma(camInv.m12(), py, fma(camInv.m22(), pz, camInv.m32())));
			float u = fma(ux, wx, fma(uy, wy, uz * wz));
			float v = fma(vx, wx, fma(vy, wy, vz * wz));

			int light = layout.light >= 0 ? FastVertexBuffer.packUv(
				emission == 0 ? instance.getLightCoords(i) : instance.getLightCoordsWithEmission(i, emission)) : 0;
			if (layout == FastVertexLayout.ENTITY) {
				FastVertexBuffer.attributesEntity(address, packedWhite, u, v, packedOverlay, light, packedNormal);
			} else {
				FastVertexBuffer.attributes(address, layout, packedWhite, u, v, light, packedOverlay, packedNormal);
			}
		}
		FastVertexBuffer.finish(builder, address - stride, 4);
		return true;
	}

	private static boolean write(VertexConsumer consumer, PoseStack.Pose pose, float x, float y, float z,
			BakedQuad quad, QuadInstance instance) {
		float u0 = 0.0f, du = 1.0f, v0 = 0.0f, dv = 1.0f;
		boolean remapUv = false;
		if (consumer instanceof SpriteExpander expander) {
			TextureAtlasSprite sprite = expander.ephemera$sprite();
			if (sprite == null) {
				return false;
			}
			consumer = expander.ephemera$delegate();
			u0 = sprite.getU0();
			du = sprite.getU1() - u0;
			v0 = sprite.getV0();
			dv = sprite.getV1() - v0;
			remapUv = true;
		}
		FastBufferState builder = FastVertexBuffer.access(consumer);
		FastVertexLayout layout = FastVertexBuffer.layout(builder);
		Vector3fc p0, p1, p2, p3;
		if (layout == null || !layout.model || (p0 = quad.position0()) == null || (p1 = quad.position1()) == null
				|| (p2 = quad.position2()) == null || (p3 = quad.position3()) == null) {
			return false;
		}
		int normal = 0;
		if (layout.normal >= 0) {
			Direction dir = quad.direction();
			if (pose == null) {
				normal = FastVertexTransforms.cardinalNormalIdentity(dir);
			} else if ((Object) pose instanceof PoseAccess access) {
				normal = FastVertexTransforms.cardinalNormal(pose.normal(), access.ephemera$trustedNormals(), dir);
			} else {
				return false;
			}
		}
		int emission = layout.light >= 0 ? quad.materialInfo().lightEmission() : 0;
		int packedOverlay = layout.overlay >= 0 ? FastVertexBuffer.packUv(instance.overlayCoords()) : 0;
		Matrix4f matrix = pose == null ? null : pose.pose();
		int properties = matrix == null ? 0 : matrix.properties();
		boolean identity = matrix != null && (properties & Matrix4fc.PROPERTY_IDENTITY) != 0;
		boolean translation = matrix != null && !identity && (properties & Matrix4fc.PROPERTY_TRANSLATION) != 0;
		float m00 = 0, m01 = 0, m02 = 0, m10 = 0, m11 = 0, m12 = 0, m20 = 0, m21 = 0, m22 = 0;
		float m30 = 0, m31 = 0, m32 = 0;
		if (matrix != null && !identity) {
			m30 = matrix.m30(); m31 = matrix.m31(); m32 = matrix.m32();
			if (!translation) {
				m00 = matrix.m00(); m01 = matrix.m01(); m02 = matrix.m02();
				m10 = matrix.m10(); m11 = matrix.m11(); m12 = matrix.m12();
				m20 = matrix.m20(); m21 = matrix.m21(); m22 = matrix.m22();
			}
		}
		long address = FastVertexBuffer.reserve(builder, layout, 4);
		if (address == 0) {
			return false;
		}
		int stride = layout.stride;
		if (!remapUv) {
			if (layout == FastVertexLayout.ENTITY) {
				if (matrix == null) {
					writeEntityOffset(address, stride, p0, p1, p2, p3, quad, instance, emission, packedOverlay, normal, x, y, z);
				} else if (identity) {
					writeEntityIdentity(address, stride, p0, p1, p2, p3, quad, instance, emission, packedOverlay, normal);
				} else if (translation) {
					writeEntityOffset(address, stride, p0, p1, p2, p3, quad, instance, emission, packedOverlay, normal, m30, m31, m32);
				} else {
					writeEntityMatrix(address, stride, p0, p1, p2, p3, quad, instance, emission, packedOverlay, normal,
						m00, m01, m02, m10, m11, m12, m20, m21, m22, m30, m31, m32);
				}
				FastVertexBuffer.finish(builder, address + stride * 3L, 4);
				return true;
			}
			if (layout == FastVertexLayout.BLOCK && matrix == null) {
				writeBlockVert(address, p0, quad.packedUV0(), instance, 0, emission, x, y, z);
				writeBlockVert(address + stride, p1, quad.packedUV1(), instance, 1, emission, x, y, z);
				writeBlockVert(address + stride * 2L, p2, quad.packedUV2(), instance, 2, emission, x, y, z);
				long last = address + stride * 3L;
				writeBlockVert(last, p3, quad.packedUV3(), instance, 3, emission, x, y, z);
				FastVertexBuffer.finish(builder, last, 4);
				return true;
			}
		}
		boolean isEntity = layout == FastVertexLayout.ENTITY;
		boolean isBlock = layout == FastVertexLayout.BLOCK;
		boolean hasColor = layout.color >= 0;
		boolean hasLight = layout.light >= 0;
		for (int i = 0; i < 4; i++, address += stride) {
			Vector3fc position = switch (i) {
				case 0 -> p0;
				case 1 -> p1;
				case 2 -> p2;
				default -> p3;
			};
			long uv = quad.packedUV(i);
			float px = position.x(), py = position.y(), pz = position.z();
			if (matrix == null) {
				FastVertexBuffer.position(address, px + x, py + y, pz + z);
			} else if (identity) {
				FastVertexBuffer.position(address, px, py, pz);
			} else if (translation) {
				FastVertexBuffer.position(address, px + m30, py + m31, pz + m32);
			} else {
				FastVertexBuffer.position(address,
					fma(m00, px, fma(m10, py, fma(m20, pz, m30))),
					fma(m01, px, fma(m11, py, fma(m21, pz, m31))),
					fma(m02, px, fma(m12, py, fma(m22, pz, m32))));
			}
			float u = UVPair.unpackU(uv);
			float v = UVPair.unpackV(uv);
			if (remapUv) {
				u = fma(u, du, u0);
				v = fma(v, dv, v0);
			}
			if (isEntity) {
				int rawLight = emission == 0 ? instance.getLightCoords(i) : instance.getLightCoordsWithEmission(i, emission);
				FastVertexBuffer.attributesEntity(address, FastVertexBuffer.packColor(instance.getColor(i)),
					u, v, packedOverlay, FastVertexBuffer.packUv(rawLight), normal);
			} else if (isBlock) {
				int rawLight = emission == 0 ? instance.getLightCoords(i) : instance.getLightCoordsWithEmission(i, emission);
				FastVertexBuffer.attributesBlock(address, FastVertexBuffer.packColor(instance.getColor(i)),
					u, v, FastVertexBuffer.packUv(rawLight));
			} else {
				int packedColor = hasColor ? FastVertexBuffer.packColor(instance.getColor(i)) : 0;
				int packedLight = hasLight ? FastVertexBuffer.packUv(
					emission == 0 ? instance.getLightCoords(i) : instance.getLightCoordsWithEmission(i, emission)) : 0;
				FastVertexBuffer.attributes(address, layout, packedColor, u, v, packedLight, packedOverlay, normal);
			}
		}
		FastVertexBuffer.finish(builder, address - stride, 4);
		return true;
	}

	private static void writeEntityMatrix(long address, int stride, Vector3fc p0, Vector3fc p1, Vector3fc p2, Vector3fc p3,
			BakedQuad quad, QuadInstance instance, int emission, int packedOverlay, int normal,
			float m00, float m01, float m02, float m10, float m11, float m12,
			float m20, float m21, float m22, float m30, float m31, float m32) {
		float x0 = p0.x(), y0 = p0.y(), z0 = p0.z();
		FastVertexBuffer.position(address,
			fma(m00, x0, fma(m10, y0, fma(m20, z0, m30))),
			fma(m01, x0, fma(m11, y0, fma(m21, z0, m31))),
			fma(m02, x0, fma(m12, y0, fma(m22, z0, m32))));
		writeEntityAttrs(address, quad.packedUV0(), instance, 0, emission, packedOverlay, normal);
		address += stride;

		float x1 = p1.x(), y1 = p1.y(), z1 = p1.z();
		FastVertexBuffer.position(address,
			fma(m00, x1, fma(m10, y1, fma(m20, z1, m30))),
			fma(m01, x1, fma(m11, y1, fma(m21, z1, m31))),
			fma(m02, x1, fma(m12, y1, fma(m22, z1, m32))));
		writeEntityAttrs(address, quad.packedUV1(), instance, 1, emission, packedOverlay, normal);
		address += stride;

		float x2 = p2.x(), y2 = p2.y(), z2 = p2.z();
		FastVertexBuffer.position(address,
			fma(m00, x2, fma(m10, y2, fma(m20, z2, m30))),
			fma(m01, x2, fma(m11, y2, fma(m21, z2, m31))),
			fma(m02, x2, fma(m12, y2, fma(m22, z2, m32))));
		writeEntityAttrs(address, quad.packedUV2(), instance, 2, emission, packedOverlay, normal);
		address += stride;

		float x3 = p3.x(), y3 = p3.y(), z3 = p3.z();
		FastVertexBuffer.position(address,
			fma(m00, x3, fma(m10, y3, fma(m20, z3, m30))),
			fma(m01, x3, fma(m11, y3, fma(m21, z3, m31))),
			fma(m02, x3, fma(m12, y3, fma(m22, z3, m32))));
		writeEntityAttrs(address, quad.packedUV3(), instance, 3, emission, packedOverlay, normal);
	}

	private static void writeEntityOffset(long address, int stride, Vector3fc p0, Vector3fc p1, Vector3fc p2, Vector3fc p3,
			BakedQuad quad, QuadInstance instance, int emission, int packedOverlay, int normal,
			float ox, float oy, float oz) {
		FastVertexBuffer.position(address, p0.x() + ox, p0.y() + oy, p0.z() + oz);
		writeEntityAttrs(address, quad.packedUV0(), instance, 0, emission, packedOverlay, normal);
		address += stride;

		FastVertexBuffer.position(address, p1.x() + ox, p1.y() + oy, p1.z() + oz);
		writeEntityAttrs(address, quad.packedUV1(), instance, 1, emission, packedOverlay, normal);
		address += stride;

		FastVertexBuffer.position(address, p2.x() + ox, p2.y() + oy, p2.z() + oz);
		writeEntityAttrs(address, quad.packedUV2(), instance, 2, emission, packedOverlay, normal);
		address += stride;

		FastVertexBuffer.position(address, p3.x() + ox, p3.y() + oy, p3.z() + oz);
		writeEntityAttrs(address, quad.packedUV3(), instance, 3, emission, packedOverlay, normal);
	}

	private static void writeEntityIdentity(long address, int stride, Vector3fc p0, Vector3fc p1, Vector3fc p2, Vector3fc p3,
			BakedQuad quad, QuadInstance instance, int emission, int packedOverlay, int normal) {
		FastVertexBuffer.position(address, p0.x(), p0.y(), p0.z());
		writeEntityAttrs(address, quad.packedUV0(), instance, 0, emission, packedOverlay, normal);
		address += stride;

		FastVertexBuffer.position(address, p1.x(), p1.y(), p1.z());
		writeEntityAttrs(address, quad.packedUV1(), instance, 1, emission, packedOverlay, normal);
		address += stride;

		FastVertexBuffer.position(address, p2.x(), p2.y(), p2.z());
		writeEntityAttrs(address, quad.packedUV2(), instance, 2, emission, packedOverlay, normal);
		address += stride;

		FastVertexBuffer.position(address, p3.x(), p3.y(), p3.z());
		writeEntityAttrs(address, quad.packedUV3(), instance, 3, emission, packedOverlay, normal);
	}

	private static void writeEntityAttrs(long address, long uv, QuadInstance instance, int i,
			int emission, int packedOverlay, int normal) {
		int rawLight = emission == 0 ? instance.getLightCoords(i) : instance.getLightCoordsWithEmission(i, emission);
		FastVertexBuffer.attributesEntity(address, FastVertexBuffer.packColor(instance.getColor(i)),
			UVPair.unpackU(uv), UVPair.unpackV(uv), packedOverlay, FastVertexBuffer.packUv(rawLight), normal);
	}

	private static void writeBlockVert(long address, Vector3fc pos, long uv, QuadInstance instance, int i,
			int emission, float x, float y, float z) {
		FastVertexBuffer.position(address, pos.x() + x, pos.y() + y, pos.z() + z);
		int rawLight = emission == 0 ? instance.getLightCoords(i) : instance.getLightCoordsWithEmission(i, emission);
		FastVertexBuffer.attributesBlock(address, FastVertexBuffer.packColor(instance.getColor(i)),
			UVPair.unpackU(uv), UVPair.unpackV(uv), FastVertexBuffer.packUv(rawLight));
	}

	static void recordGroupedBaseHit() {
		if (inItemGroup) {
			groupMissStreak = 0;
			groupMissSkips = 0;
		}
	}

	static boolean recordGroupedBaseMissAndShouldAdmit() {
		if (!inItemGroup) {
			return true;
		}
		if (groupMissStreak < 4) {
			groupMissStreak++;
			return true;
		}
		groupMissStreak = 5;
		if (++groupMissSkips >= GROUP_CACHE_PROBE_PERIOD) {
			groupMissSkips = 0;
			return true;
		}
		return false;
	}

	static void setInItemGroupForTest(boolean active) {
		inItemGroup = active;
	}

	static void resetGroupCachePolicyForTest() {
		inItemGroup = false;
		groupMissStreak = 0;
		groupMissSkips = 0;
	}

	static boolean allowsGroupedFoilAdmission() {
		return !inItemGroup || groupMissStreak <= 4;
	}

	static long writeFoilPosTexFromBaseForTest(long dstAddr, int dstStride, long baseAddr, int baseStride,
			long[] packedUvs, int start, int end) {
		return writeFoilPosTexFromBase(dstAddr, dstStride, baseAddr, baseStride, packedUvs, start, end);
	}

	static long writeFoilPosTexComputeForTest(long dstAddr, int dstStride, Matrix4f matrix,
			float[] xyz, long[] packedUvs, int start, int end) {
		return writeFoilPosTexCompute(dstAddr, dstStride, matrix, xyz, packedUvs, start, end);
	}

	static long writeBasePosAndSaveXyzForTest(long entityAddr, int entityStride, long xyzOut, Matrix4f matrix,
			float[] xyz, long[] packedUvs, int start, int end) {
		CachedItemQuadList.FastMeta meta = new CachedItemQuadList.FastMeta(
			null, xyz, packedUvs, new byte[end], 0, null, null);
		int[] normals = new int[6];
		return writeCachedEntityUniformAndSaveXyz(entityAddr, entityStride, xyzOut, matrix, meta, normals,
			start, end, -1, 0, 0, 0L);
	}
}
