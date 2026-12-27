package com.ephemera.render.fastwrite;

import com.ephemera.render.terrain.VisibleSpriteTracker;
import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.RandomAccess;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.joml.Vector3fc;
import org.jspecify.annotations.Nullable;

/**
 * Immutable array-backed {@link BakedQuad} list shared directly across frames by
 * {@code CuboidItemModelWrapper} without per-frame {@code ArrayList.addAll} copies.
 * Carries precomputed translucency and position-validity flags so item submission and
 * {@link FastQuadWriter} skip per-quad scans and {@code List.get} bounds checks.
 */
public final class CachedItemQuadList extends AbstractList<BakedQuad> implements RandomAccess {
	/** Precomputed contiguous {@link RenderType} run boundaries for {@code itemRenderType()}. */
	public static final class MaterialRuns {
		public final RenderType[] types;
		public final int[] starts;
		public final int[] ends;
		public final int[] dirMasks;
		public final int count;

		MaterialRuns(RenderType[] types, int[] starts, int[] ends, int[] dirMasks, int count) {
			this.types = types;
			this.starts = starts;
			this.ends = ends;
			this.dirMasks = dirMasks;
			this.count = count;
		}
	}

	/**
	 * Precomputed immutable per-quad metadata paired with live {@link Vector3fc} references so
	 * {@link FastQuadWriter} avoids dereferencing {@link BakedQuad}, {@link BakedQuad.MaterialInfo},
	 * and {@code Direction} inside hot vertex loops.
	 */
	static final class FastMeta {
		final Vector3fc[] positions;
		final float[] xyz;
		final long[] packedUvs;
		final byte[] dirOrdinals;
		final int dirMask;
		final int @Nullable [] tintIndices;
		final byte @Nullable [] emissions;

		FastMeta(Vector3fc[] positions, float[] xyz, long[] packedUvs, byte[] dirOrdinals, int dirMask,
				int @Nullable [] tintIndices, byte @Nullable [] emissions) {
			this.positions = positions;
			this.xyz = xyz;
			this.packedUvs = packedUvs;
			this.dirOrdinals = dirOrdinals;
			this.dirMask = dirMask;
			this.tintIndices = tintIndices;
			this.emissions = emissions;
		}
	}

	public final BakedQuad[] array;
	public final boolean hasTranslucency;
	public final boolean allPositionsNonNull;
	/** The real normals of quads that do not face their direction, null for the others. Null if there are none. */
	final @Nullable Vector3fc @Nullable [] slanted;

	public CachedItemQuadList(BakedQuad[] array, boolean hasTranslucency, boolean allPositionsNonNull) {
		this(array, hasTranslucency, allPositionsNonNull, null);
	}

	public CachedItemQuadList(BakedQuad[] array, boolean hasTranslucency, boolean allPositionsNonNull, @Nullable Vector3fc @Nullable [] slanted) {
		this.slanted = slanted;
		this.array = array;
		this.hasTranslucency = hasTranslucency;
		this.allPositionsNonNull = allPositionsNonNull;
	}

	// Only baked CuboidItemModelWrapper quad lists (immutable after model baking; caches are
	// cleared on resource reload / world unload) take this path. Never retain pose, light, tint or foil state.
	private volatile FastMeta fastMeta;
	private volatile MaterialRuns itemRuns;
	private static final int[] NO_ANIMATED_SPRITES = new int[0];
	private int[] animatedSpriteIds = NO_ANIMATED_SPRITES;
	private int spriteGeneration = -1;
	private long stampedTick = Long.MIN_VALUE;

	public MaterialRuns itemRuns() {
		MaterialRuns result = this.itemRuns;
		if (result == null) {
			int len = array.length;
			if (len == 0) {
				result = new MaterialRuns(new RenderType[0], new int[0], new int[0], new int[0], 0);
			} else {
				int cap = 1;
				RenderType prev = array[0].materialInfo().itemRenderType();
				for (int i = 1; i < len; i++) {
					RenderType cur = array[i].materialInfo().itemRenderType();
					if (cur != prev) {
						cap++;
						prev = cur;
					}
				}
				RenderType[] types = new RenderType[cap];
				int[] starts = new int[cap];
				int[] ends = new int[cap];
				int[] dirMasks = new int[cap];
				int run = 0;
				int i = 0;
				while (i < len) {
					RenderType type = array[i].materialInfo().itemRenderType();
					int mask = 1 << array[i].direction().ordinal();
					int end = i + 1;
					while (end < len && array[end].materialInfo().itemRenderType() == type) {
						mask |= 1 << array[end].direction().ordinal();
						end++;
					}
					types[run] = type;
					starts[run] = i;
					ends[run] = end;
					dirMasks[run] = mask;
					run++;
					i = end;
				}
				result = new MaterialRuns(types, starts, ends, dirMasks, run);
			}
			this.itemRuns = result;
		}
		return result;
	}

	FastMeta fastMeta() {
		FastMeta result = this.fastMeta;
		if (result == null) {
			int len = array.length;
			Vector3fc[] pos = new Vector3fc[len * 4];
			float[] xyz = new float[len * 12];
			long[] uvs = new long[len * 4];
			byte[] dirs = new byte[len];
			int dirMask = 0;
			int[] tints = null;
			byte[] emissions = null;
			for (int i = 0; i < len; i++) {
				BakedQuad q = array[i];
				int base = i << 2;
				Vector3fc p0 = q.position0();
				Vector3fc p1 = q.position1();
				Vector3fc p2 = q.position2();
				Vector3fc p3 = q.position3();
				pos[base] = p0;
				pos[base + 1] = p1;
				pos[base + 2] = p2;
				pos[base + 3] = p3;
				int xBase = i * 12;
				xyz[xBase] = p0.x(); xyz[xBase + 1] = p0.y(); xyz[xBase + 2] = p0.z();
				xyz[xBase + 3] = p1.x(); xyz[xBase + 4] = p1.y(); xyz[xBase + 5] = p1.z();
				xyz[xBase + 6] = p2.x(); xyz[xBase + 7] = p2.y(); xyz[xBase + 8] = p2.z();
				xyz[xBase + 9] = p3.x(); xyz[xBase + 10] = p3.y(); xyz[xBase + 11] = p3.z();
				uvs[base] = q.packedUV0();
				uvs[base + 1] = q.packedUV1();
				uvs[base + 2] = q.packedUV2();
				uvs[base + 3] = q.packedUV3();
				int dirOrd = q.direction().ordinal();
				dirs[i] = (byte) dirOrd;
				dirMask |= 1 << dirOrd;
				BakedQuad.MaterialInfo info = q.materialInfo();
				if (info.isTinted()) {
					if (tints == null) {
						tints = new int[len];
						Arrays.fill(tints, 0, i, -1);
					}
					tints[i] = info.tintIndex();
				} else if (tints != null) {
					tints[i] = -1;
				}
				int em = info.lightEmission();
				if (em != 0) {
					if (emissions == null) {
						emissions = new byte[len];
					}
					emissions[i] = (byte) em;
				}
			}
			result = new FastMeta(pos, xyz, uvs, dirs, dirMask, tints, emissions);
			this.fastMeta = result;
		}
		return result;
	}

	org.joml.Vector3fc[] positions() {
		return fastMeta().positions;
	}

	/** True when any quad in this immutable list specifies non-zero light emission. */
	public boolean hasEmissions() {
		return fastMeta().emissions != null;
	}

	/** Per-quad tint index array (entries {@code < 0} are untinted), or {@code null} when untinted. */
	public int @Nullable [] tintIndices() {
		return fastMeta().tintIndices;
	}

	public void stampAllSprites() {
		long tick = VisibleSpriteTracker.atlasTick();
		if (stampedTick == tick) return;
		int generation = (int) (tick >>> 32);
		if (spriteGeneration != generation) {
			rebuildAnimatedSprites();
			spriteGeneration = generation;
		} else if (animatedSpriteIds.length == 0) {
			return;
		}
		for (int id : animatedSpriteIds) VisibleSpriteTracker.stampExternalId(id, generation);
		stampedTick = tick;
	}

	private void rebuildAnimatedSprites() {
		int[] ids = NO_ANIMATED_SPRITES;
		int count = 0;
		outer: for (BakedQuad quad : array) {
			var sprite = quad.materialInfo().sprite();
			int id = sprite == null ? -1 : VisibleSpriteTracker.idOf(sprite);
			if (id < 0) continue;
			for (int i = 0; i < count; i++) {
				if (ids[i] == id) continue outer;
			}
			if (count == ids.length) ids = Arrays.copyOf(ids, Math.max(1, count * 2));
			ids[count++] = id;
		}
		animatedSpriteIds = count == ids.length ? ids : Arrays.copyOf(ids, count);
	}

	// Partial consumers must not mark quads outside their range or suppress later ranges.
	void stampSprites(int start, int end) {
		if (start == 0 && end == array.length) {
			stampAllSprites();
			return;
		}
		long tick = VisibleSpriteTracker.atlasTick();
		if (stampedTick == tick) return;
		int generation = (int) (tick >>> 32);
		if (spriteGeneration == generation && animatedSpriteIds.length == 0) return;
		int previous = -1;
		for (int i = start; i < end; i++) {
			var sprite = array[i].materialInfo().sprite();
			int id = sprite == null ? -1 : VisibleSpriteTracker.idOf(sprite);
			if (id >= 0 && id != previous) VisibleSpriteTracker.stampExternalId(id, generation);
			previous = id;
		}
	}

	public static CachedItemQuadList of(List<BakedQuad> source, boolean hasTranslucency) {
		BakedQuad[] arr = source.toArray(new BakedQuad[0]);
		boolean nonNull = true;
		for (BakedQuad q : arr) {
			if (q == null || q.position0() == null || q.position1() == null || q.position2() == null || q.position3() == null) {
				nonNull = false;
				break;
			}
		}
		return new CachedItemQuadList(arr, hasTranslucency, nonNull);
	}

	@Override
	public BakedQuad get(int index) {
		return array[index];
	}

	@Override
	public int size() {
		return array.length;
	}
}
